// The test server of the kiteplayer-web-worker browser tests, beside the clips under /testmedia/.
// It keeps the requests for clips, and serves live HLS and DASH manifests that grow with time, a
// manifest of several DASH periods, a redirect, a playlist of signed segments that expire, an
// HLS master with a WebVTT subtitle set, and any clip at a limited rate.
// KitePlayerWorkerBrowserTest reads it under /kite-probe/.

import fs from "node:fs";
import path from "node:path";

/**
 * Sends the bytes [start, end] of [file] at no more than [bitsPerSecond], in a slice every 20 ms,
 * as a link of that speed delivers them (#724).
 */
function sendLimited(request, response, file, bitsPerSecond) {
  let stat;
  try {
    stat = fs.statSync(file);
  } catch {
    stat = null;
  }
  if (!stat || !stat.isFile()) {
    response.writeHead(404);
    return response.end();
  }
  let start = 0;
  let end = stat.size - 1;
  let status = 200;
  const headers = { "Content-Type": "application/octet-stream", "Accept-Ranges": "bytes", "Cache-Control": "no-store" };
  const range = /^bytes=(\d*)-(\d*)$/.exec(request.headers.range || "");
  if (range && range[1]) {
    start = Number(range[1]);
    if (range[2]) end = Math.min(Number(range[2]), stat.size - 1);
    if (start >= stat.size) {
      response.writeHead(416, { "Content-Range": `bytes */${stat.size}` });
      return response.end();
    }
    status = 206;
    headers["Content-Range"] = `bytes ${start}-${end}/${stat.size}`;
  }
  headers["Content-Length"] = String(end - start + 1);
  response.writeHead(status, headers);
  if (request.method === "HEAD") return response.end();
  const slice = Math.max(1, Math.floor(bitsPerSecond / 8 / 50));
  const descriptor = fs.openSync(file, "r");
  let next = start;
  const timer = setInterval(() => {
    if (response.destroyed || next > end) {
      clearInterval(timer);
      fs.closeSync(descriptor);
      if (!response.destroyed) response.end();
      return;
    }
    const length = Math.min(slice, end - next + 1);
    const bytes = Buffer.alloc(length);
    fs.readSync(descriptor, bytes, 0, length, next);
    next += length;
    response.write(bytes);
  }, 20);
}

/**
 * Returns a handler that answers a request and returns true, or returns false to let the files
 * answer. [root] is the repository, whose `testmedia` folder the limited route reads.
 */
export function probeHandler(root) {
  const probe = { asked: [], manifests: 0, periodFetches: 0, epoch: Date.now(), expired: false };

  const liveHls = () => {
    const count = Math.min(6, 2 + Math.floor((Date.now() - probe.epoch) / 2000));
    const lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:2", "#EXT-X-MEDIA-SEQUENCE:0"];
    for (let i = 0; i < count; i++) lines.push("#EXTINF:2.000000,", "/testmedia/hls/ts-0-" + i + ".ts");
    if (count === 6) lines.push("#EXT-X-ENDLIST");
    return lines.join("\n") + "\n";
  };

  const liveDash = (origin, ended) => {
    const set = (type, id, attributes) =>
      '<AdaptationSet contentType="' + type + '"><Representation id="' + id + '" ' + attributes + '>' +
      '<SegmentTemplate timescale="1" duration="2" startNumber="1" initialization="' + origin + '/testmedia/dash/separate-' + id +
      '-init.m4s" media="' + origin + '/testmedia/dash/separate-' + id + '-$Number%05d$.m4s"/></Representation></AdaptationSet>';
    const head = ended
      ? 'type="static" mediaPresentationDuration="PT70S" minBufferTime="PT2S"'
      : 'type="dynamic" availabilityStartTime="' + new Date(probe.epoch - 6000).toISOString() + '" publishTime="' +
        new Date().toISOString() + '" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT30S" minBufferTime="PT2S"';
    return '<?xml version="1.0" encoding="utf-8"?>\n<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" ' + head + '>' +
      '<Period id="0" start="PT0S">' +
      set("video", "0", 'mimeType="video/mp4" codecs="avc1.42c00d" bandwidth="300000" width="320" height="180"') +
      set("audio", "2", 'mimeType="audio/mp4" codecs="mp4a.40.2" bandwidth="96000" audioSamplingRate="48000"') +
      '</Period></MPD>\n';
  };

  const periods = (names, live) => {
    const set = (name, type, id, attributes) =>
      '<AdaptationSet id="' + id + '" contentType="' + type + '"' + (type === "audio" ? ' lang="en"' : '') + '>' +
      '<Representation id="' + id + '" ' + attributes + '>' +
      '<SegmentTemplate timescale="1000000" duration="2000000" startNumber="1" media="/testmedia/dash/period-' + name +
      '-$RepresentationID$-$Number$.m4s" initialization="/testmedia/dash/period-' + name + '-$RepresentationID$-init.m4s"/>' +
      '</Representation></AdaptationSet>';
    const head = live
      ? 'type="dynamic" availabilityStartTime="' + new Date(probe.epoch - 16000).toISOString() +
        '" minimumUpdatePeriod="PT2S" timeShiftBufferDepth="PT20S"'
      : 'type="static" mediaPresentationDuration="PT' + (names.length * 20) + 'S"';
    return '<?xml version="1.0" encoding="utf-8"?>\n<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" ' + head + '>' +
      names.map((name, index) => {
        const size = name === "b" ? 'width="640" height="360"' : 'width="320" height="180"';
        return '<Period id="' + name + '" start="PT' + (index * 20) + 'S" duration="PT20S">' +
          set(name, "video", "0", 'mimeType="video/mp4" codecs="avc1.42c01e" bandwidth="300000" ' + size) +
          set(name, "audio", "1", 'mimeType="audio/mp4" codecs="mp4a.40.2" bandwidth="96000"') + '</Period>';
      }).join("") + '</MPD>\n';
  };

  return (request, response) => {
    // A server that works and lets no other page read from it (#1783).
    if (request.url.startsWith("/kite-probe/private/")) {
      probe.asked.push({ clip: "private " + request.method, host: request.headers.host, range: null, marked: null, at: Date.now() - probe.epoch });
      response.writeHead(200, { "Content-Type": "video/mp4", "Cache-Control": "no-store" });
      response.end(request.method === "HEAD" ? undefined : Buffer.alloc(1000));
      return true;
    }
    response.setHeader("Access-Control-Allow-Origin", "*");
    response.setHeader("Access-Control-Allow-Headers", "*");
    response.setHeader("Access-Control-Expose-Headers", "Content-Range, Content-Length, Date");
    if (request.method === "OPTIONS") {
      response.writeHead(204);
      response.end();
      return true;
    }
    const url = request.url;
    const send = (type, body) => {
      response.writeHead(200, { "Content-Type": type, "Cache-Control": "no-store" });
      response.end(body);
      return true;
    };
    const keep = (clip, range = null, marked = null) =>
      probe.asked.push({ clip, host: request.headers.host, range, marked, at: Date.now() - probe.epoch });
    if (url.startsWith("/testmedia/")) {
      keep(url.slice("/testmedia/".length), request.headers.range || null, request.headers["x-kite-test"] || null);
    }
    if (!url.startsWith("/kite-probe/")) return false;
    const parsed = new URL(url, "http://probe");
    const name = parsed.pathname.slice("/kite-probe/".length);
    if (name === "reset") {
      probe.asked = [];
      probe.manifests = 0;
      probe.periodFetches = 0;
      probe.epoch = Date.now();
      probe.expired = false;
      return send("text/plain", "ok");
    }
    if (name === "asked") return send("application/json", JSON.stringify({ asked: probe.asked, manifests: probe.manifests }));
    if (name === "live.m3u8") return send("application/vnd.apple.mpegurl", liveHls());
    if (name === "live.mpd") {
      probe.manifests++;
      keep("live.mpd", null, request.headers["x-kite-test"] || null);
      return send("application/dash+xml", liveDash(parsed.searchParams.get("origin") || "", parsed.searchParams.get("ended") === "1"));
    }
    if (name === "periods.mpd") return send("application/dash+xml", periods(["a", "b", "c"], false));
    // A plain M3U list of two clips, for the worker's readPlaylist (#907).
    if (name === "items.m3u") return send("audio/x-mpegurl", "#EXTM3U\n#EXTINF:10,Sync\n/testmedia/sync1080p30.mp4\n/testmedia/sparse-keyframes.mp4\n");
    if (name === "live-periods.mpd") {
      keep(name);
      return send("application/dash+xml", periods(++probe.periodFetches > 1 ? ["a", "b"] : ["a"], true));
    }
    // Six segments of the 320x180 variant behind signed addresses, which the CDN refuses with
    // 403 once the test calls expire, as it refuses a token that expired while the stream played (#546).
    if (name === "expire") {
      probe.expired = true;
      return send("text/plain", "ok");
    }
    if (name === "expiring.m3u8") {
      const lines = ["#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:2", "#EXT-X-MEDIA-SEQUENCE:0"];
      for (let i = 0; i < 6; i++) lines.push("#EXTINF:2.000000,", "/kite-probe/signed/ts-0-" + i + ".ts?token=old");
      lines.push("#EXT-X-ENDLIST");
      return send("application/vnd.apple.mpegurl", lines.join("\n") + "\n");
    }
    if (name.startsWith("signed/")) {
      const file = name.slice("signed/".length);
      keep(name);
      if (probe.expired) {
        response.writeHead(403);
        response.end();
        return true;
      }
      response.writeHead(302, { Location: "/testmedia/hls/" + file });
      response.end();
      return true;
    }
    // A master with an English and a German sound rendition of hls/alt, English the default (#902).
    if (name === "languages.m3u8") {
      return send("application/vnd.apple.mpegurl", [
        "#EXTM3U",
        '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,URI="/testmedia/hls/alt-1.m3u8?lang=en"',
        '#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="Deutsch",LANGUAGE="de",DEFAULT=NO,AUTOSELECT=YES,URI="/testmedia/hls/alt-1.m3u8?lang=de"',
        '#EXT-X-STREAM-INF:BANDWIDTH=400000,RESOLUTION=320x180,AUDIO="sound"',
        "/testmedia/hls/alt-0.m3u8",
      ].join("\n") + "\n");
    }
    // A master with a WebVTT subtitle set beside the 320x180 variant of hls/ts (#546).
    if (name === "vtt.m3u8") {
      return send("application/vnd.apple.mpegurl", [
        "#EXTM3U",
        '#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="English",LANGUAGE="en",DEFAULT=NO,AUTOSELECT=NO,URI="/kite-probe/subs.m3u8"',
        '#EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=320x180,SUBTITLES="subs"',
        "/testmedia/hls/ts-0.m3u8",
      ].join("\n") + "\n");
    }
    if (name === "subs.m3u8") {
      return send("application/vnd.apple.mpegurl", [
        "#EXTM3U", "#EXT-X-VERSION:3", "#EXT-X-TARGETDURATION:12", "#EXT-X-PLAYLIST-TYPE:VOD",
        "#EXTINF:12.000000,", "/kite-probe/subs.vtt", "#EXT-X-ENDLIST",
      ].join("\n") + "\n");
    }
    if (name === "subs.vtt") {
      keep(name);
      return send("text/vtt", "WEBVTT\n\n00:00:00.500 --> 00:00:05.000\nThe first line\n\n00:00:05.000 --> 00:00:11.000\nThe second line\n");
    }
    // A clip of testmedia at a limited rate, `slow/<clip>?bits=<bits per second>` (#724).
    if (name.startsWith("slow/")) {
      const clip = name.slice("slow/".length);
      keep(name, request.headers.range || null);
      const base = path.resolve(root, "testmedia");
      const file = path.resolve(base, clip);
      if (!file.startsWith(base + path.sep)) {
        response.writeHead(404);
        response.end();
        return true;
      }
      response.setHeader("Access-Control-Expose-Headers", "Content-Range, Content-Length, Accept-Ranges, Date");
      sendLimited(request, response, file, Number(parsed.searchParams.get("bits") || "20000000"));
      return true;
    }
    // 1000 numbered bytes from a server that lets every page read it and exposes no header, so a page
    // sees no Content-Range and no Accept-Ranges (#1782). `plain/whole` answers `bytes=0-` with 200, as some
    // servers do, `plain/none` serves no range at all, and `plain/short` leaves out the last 100 bytes.
    // `plain/parts` has 4500 bytes and sends at most 1000 of them for a range, and a browser may keep it.
    if (name.startsWith("plain/")) {
      const kind = name.slice("plain/".length);
      keep(name, request.headers.range || null);
      response.removeHeader("Access-Control-Expose-Headers");
      const size = kind === "parts" ? 4500 : 1000;
      const kept = kind === "parts" ? "max-age=600" : "no-store";
      const body = Buffer.from(Array.from({ length: size }, (_, i) => i % 251));
      const range = /^bytes=(\d+)-(\d*)$/.exec(request.headers.range || "");
      if (!range || kind === "none" || (kind === "whole" && range[0] === "bytes=0-")) {
        response.writeHead(200, { "Content-Type": "video/mp4", "Content-Length": String(size), "Cache-Control": kept });
        response.end(body);
        return true;
      }
      const start = Number(range[1]);
      let end = range[2] ? Math.min(Number(range[2]), size - 1) : size - 1;
      if (kind === "short" && start > 0) end = Math.min(end, 899);
      if (kind === "parts") end = Math.min(end, start + 999);
      response.writeHead(206, {
        "Content-Type": "video/mp4", "Content-Range": `bytes ${start}-${end}/${size}`, "Content-Length": String(end - start + 1), "Cache-Control": kept,
      });
      response.end(body.subarray(start, end + 1));
      return true;
    }
    if (name.startsWith("moved/")) {
      keep(name);
      response.writeHead(302, { Location: "/testmedia/" + name.slice("moved/".length) });
      response.end();
      return true;
    }
    response.writeHead(404);
    response.end();
    return true;
  };
}
