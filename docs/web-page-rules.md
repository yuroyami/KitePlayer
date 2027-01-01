# What a web page must allow

A strict page tells the browser what it may load, and a media server tells the browser which pages may read
its files. The player needs a few permissions from both. Without one of them the browser refuses a file, often
with a message that only its console shows.

[Setup](setup.md#web) says which files the page serves. This page says what the page and the servers must allow.

## The content security policy

This policy is enough for a player on the page, for the player in a worker, for ASS subtitles and for the
visualiser. Send it with the page and also with `kiteplayer-web-worker.mjs`, because a worker follows the policy
that its own file came with:

```http
Content-Security-Policy:
  default-src 'self';
  script-src 'self' 'wasm-unsafe-eval' blob:;
  worker-src 'self';
  connect-src 'self' blob: https://media.example.com;
  media-src 'self' blob:;
  img-src 'self' blob: data:;
  style-src 'self' 'unsafe-inline'
```

Put your own media servers in the place of `https://media.example.com`. A header is one line, so join the lines.

| Rule | Why the player needs it |
|---|---|
| `script-src 'self'` | The page loads the player, the codec module `kite.mjs` and the libass module `kiteass.mjs` as scripts. |
| `script-src 'wasm-unsafe-eval'` | The player, FFmpeg and libass are WebAssembly. A page with a policy compiles none without this word. It does not allow `eval`, so `'unsafe-eval'` stays out. |
| `script-src blob:` | The small program that hands the sound to the browser is made on the page, not served as a file. Without this rule the video plays with no sound. |
| `worker-src 'self'` | `KitePlayerWorker` starts the worker file. A page that plays without the worker can leave it out. |
| `connect-src` | The browser asks for `.wasm` files, playlists, segments, media files, subtitles and keys through this rule. Name the server of each. `blob:` is for a file that the user picked. |
| `media-src blob:` | Picture in picture in browsers that show only a video element there. The player plays no media address through this rule. |
| `img-src blob: data:` | The cover that the browser shows for the sound of the page is an image the player made. |
| `style-src 'unsafe-inline'` | Compose writes a `<style>` of its own. A page without Compose can leave `'unsafe-inline'` out. |

The policy allows no script inside the HTML. Put the script that loads the codec module in a file of its own, as
`kiteplayer-sample-web/resources/codec-module.mjs` does, or allow that one script with its hash.

The Kotlin Toolchain puts `import-map-loader.js` in the place of `{{kotlin.scripts}}`, and that file writes a
script into the page, which the policy refuses. The player plays without it, because the map names only a module
for Node. To keep the console quiet, load your app with `<script type="module" src="your-app.mjs"></script>` in
the place of `{{kotlin.scripts}}`, as the sample does.

If the modules come from another server, such as a CDN, name that server in `script-src` and in `connect-src`,
and let it send `Access-Control-Allow-Origin`. The worker file is the exception: a browser starts a worker only
from the page's own server.

## The player in a frame

A page inside an `<iframe>` gets sound, full screen and picture in picture only when the page around it hands
them over:

```html
<iframe src="https://player.example.com/" allow="autoplay; fullscreen; picture-in-picture; screen-wake-lock"></iframe>
```

| Word | What it is for |
|---|---|
| `autoplay` | Sound that starts from a click on the page around the frame. A click inside the frame starts the sound without it. |
| `fullscreen` | The full screen button. |
| `picture-in-picture` | The small window that stays above other windows. A browser that opens a whole document in that window refuses it from a frame, and the player then uses a video element. |
| `screen-wake-lock` | Keeps the display on while a video plays. |

A frame with a `sandbox` needs at least `allow-scripts allow-same-origin`. Without `allow-same-origin` the page
in the frame counts as a stranger to its own server, and the worker file does not load. The page in the frame
also has to allow the page around it: a `frame-ancestors` rule or an `X-Frame-Options` header can refuse that.

## The headers of the media server

A media file on the page's own server needs none of the `Access-Control` headers below. Each other server must
send them, also with the answer `206`, with errors, and with every answer to a redirect.

| Header | A file | HLS | DASH |
|---|---|---|---|
| `Access-Control-Allow-Origin: https://www.example.com` | needed | needed, for playlists, segments and keys | needed, for the manifest and segments |
| `Access-Control-Allow-Headers: Range, If-Range` | needed | needed when segments are byte ranges of one file | needed when segments are byte ranges of one file |
| `Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges, ETag, Last-Modified, Retry-After, Date` | recommended | recommended | recommended, and `Date` matters for live |
| `Accept-Ranges: bytes`, and `206` for a `Range` request | needed for a seek | only for byte ranges | only for byte ranges |

- The browser first asks with an `OPTIONS` request before some requests, for example when the app adds headers.
  Answer it with `204` and the `Access-Control-Allow` headers. `Access-Control-Max-Age: 86400` saves most of
  these extra requests.
- When the app sends its own header, such as `Authorization`, add its name to `Access-Control-Allow-Headers`.
- A browser hides every header that `Access-Control-Expose-Headers` does not name. The player then asks once more
  to learn the size of a file, cannot see that a file changed, and does not know how long a busy server wants
  it to wait.
- A page on `https` reads media from `https` only.
- Do not compress media files. A range of a compressed answer is not the range that the player asked for.
- Send `Cache-Control: no-cache` or a few seconds of `max-age` with a live playlist or manifest. Segments never
  change, so they can stay in a cache for long.

## Compress and cache the modules

The WebAssembly files are large, and they compress to well under half. Serve `.wasm`, `.mjs` and `.js` with
Brotli, or with gzip where Brotli is missing. Keep `Content-Type: application/wasm`: with another type, the
browser cannot compile the file while it still arrives.

A page, its worker file and its modules belong together. The page checks the version when it starts the worker,
and `KitePlayerWorker.start` fails when a cache still gives out the worker file of another version. Two ways
keep them together:

- Put the version in the folder, for example `/player/0.5.0/kite.mjs`, and serve that folder with
  `Cache-Control: public, max-age=31536000, immutable`. Pass the addresses in `WorkerOptions`. Files of an older
  version can stay there for pages that are still open. This way is the better one.
- Keep the plain names and serve them with `Cache-Control: no-cache`. The browser then asks each time whether the
  file changed, and downloads it only if it did.

Always serve the HTML page itself with `Cache-Control: no-cache`, since it decides which files load.

`script-src` also accepts the hash of a file. The player's files change with each version, so a policy with hashes
changes with each version too.

## How this stays true

`python3 scripts/web-tests/run.py --platform policy` reads the policy from this page and serves the tests with it.
It plays media on a page and in the worker, draws ASS subtitles, opens picture in picture and runs the visualiser
in Chrome. Anything that the browser reports as refused fails the run, and CI runs it for each change.
