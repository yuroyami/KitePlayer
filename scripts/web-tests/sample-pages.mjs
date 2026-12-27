// Opens the pages of the built web sample in headless Chrome under the content policy of the docs, presses
// play and checks that the video shows frames and that the visualiser hears and draws (#1785). Any violation
// that the browser reports fails the run.
//
// Usage: node sample-pages.mjs --site <folder of the built sample> --policy <page.md>
import path from "node:path";
import { connectToPage, consoleText, readPolicy, startChrome, startServer, watchPolicy } from "./browser.mjs";

const argument = (name) => {
  const at = process.argv.indexOf(name);
  if (at < 0) throw new Error(`Pass ${name}`);
  return path.resolve(process.argv[at + 1]);
};

const pause = (millis) => new Promise((resolve) => setTimeout(resolve, millis));

/** The pages: what each one prints once it plays, and whether its picture must move. */
const PAGES = [
  // VideoPage prints the count of presented frames every two seconds.
  { name: "the player", address: "index.html", plays: (line) => Number(/presented (\d+)/.exec(line)?.[1] ?? 0) >= 24 },
  // VizPage prints the position and the loudness of the sound it hears.
  { name: "the visualiser", address: "index.html?viz", plays: (line) => Number(/loudness ([\d.]+)/.exec(line)?.[1] ?? 0) > 0, moves: true },
];

async function open(page, port, { name, address, plays, moves }) {
  let ready = false;
  let playing = false;
  let lastLine = "nothing";
  page.lines = (line) => {
    console.log(`  ${line}`);
    lastLine = line;
    if (/ready to play/.test(line)) ready = true;
    if (plays(line)) playing = true;
  };
  const until = async (what, holds) => {
    const deadline = Date.now() + 120_000;
    while (!holds()) {
      if (Date.now() > deadline) throw new Error(`${name}: ${what} in two minutes, and the last line was: ${lastLine}`);
      await pause(100);
    }
  };
  console.log(`Opening ${name}`);
  await page.send("Page.navigate", { url: `http://localhost:${port}/${address}` });
  await until("the page was not ready", () => ready);
  await pause(1_000);
  // The play button stands in the middle of the picture.
  for (const type of ["mousePressed", "mouseReleased"]) {
    await page.send("Input.dispatchMouseEvent", { type, x: 400, y: 300, button: "left", clickCount: 1 });
  }
  await until("nothing played", () => playing);
  if (moves) {
    // The controls hide after three seconds, and what still changes then is the drawing.
    await pause(4_000);
    const picture = async () => (await page.send("Page.captureScreenshot", {
      format: "png", clip: { x: 100, y: 100, width: 600, height: 300, scale: 1 },
    })).result.data;
    const pictures = new Set();
    for (let i = 0; i < 4; i++) {
      pictures.add(await picture());
      await pause(300);
    }
    if (pictures.size < 2) throw new Error(`${name}: the picture stood still while the sound played`);
  }
  console.log(`${name} works under the policy`);
}

const args = { mounts: [{ prefix: "/", target: argument("--site") }], policy: readPolicy(argument("--policy")), probe: false };
const server = await startServer(args);
const chrome = await startChrome(["--window-size=800,600", "--use-angle=swiftshader", "--enable-unsafe-swiftshader"]);
let page;
try {
  page = await connectToPage(chrome.endpoint);
  page.onEvent(({ method, params }) => {
    if (method === "Runtime.consoleAPICalled") page.lines?.(params.args.map(consoleText).join(" "));
    if (method === "Runtime.exceptionThrown") console.log(`Uncaught: ${params.exceptionDetails.exception?.description ?? params.exceptionDetails.text}`);
  });
  await watchPolicy(page, server);
  await page.send("Runtime.enable");
  await page.send("Page.enable");
  await page.send("Emulation.setDeviceMetricsOverride", { width: 800, height: 600, deviceScaleFactor: 1, mobile: false });
  for (const each of PAGES) await open(page, server.port, each);
  if (server.violations.length > 0) throw new Error(`the browser reported ${server.violations.length} violations of the policy`);
  console.log(`RESULT ${PAGES.length} passed, 0 failed, 0 ignored`);
} catch (error) {
  console.log(`Failed: ${error?.message ?? error}`);
  console.log("RESULT 0 passed, 1 failed, 0 ignored");
  process.exitCode = 1;
} finally {
  page?.close();
  chrome.stop();
  server.close();
}
