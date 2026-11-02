// Answers range requests for the site's videos, which Workers static assets serve whole.
// Safari needs ranges to play a video: its first request asks for bytes 0-1 and expects
// just those two back. Every other file is served as a plain static asset.
//
// Also keeps open.ovenlight.app to what it is for: the join page's Open in Ovenlight on
// iPhone and the association file that makes that link open the app. Every other path there
// goes to the same path on ovenlight.app, so the site has one address and the docs keep
// their script, whose policy names ovenlight.app. What it keeps is not for search.
// Passes through bytes start to stop and ends the stream there, so no more of the file is
// read than the range asks for.
function slice(start, stop) {
  let offset = 0;
  return new TransformStream({
    transform(chunk, controller) {
      const from = Math.max(start - offset, 0);
      const to = Math.min(stop - offset, chunk.byteLength);
      if (to > from) controller.enqueue(chunk.subarray(from, to));
      offset += chunk.byteLength;
      if (offset >= stop) controller.terminate();
    },
  });
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const onOpenHost = url.hostname === "open.ovenlight.app";
    if (onOpenHost && !url.pathname.startsWith("/join") && !url.pathname.startsWith("/.well-known/")) {
      return Response.redirect(`https://ovenlight.app${url.pathname}${url.search}`, 308);
    }
    const asset = await env.ASSETS.fetch(request);
    if (onOpenHost) {
      const kept = new Response(asset.body, asset);
      kept.headers.set("X-Robots-Tag", "noindex");
      return kept;
    }
    if (asset.status !== 200 || !url.pathname.endsWith(".mp4")) return asset;
    const headers = new Headers(asset.headers);
    headers.set("Accept-Ranges", "bytes");
    const range = /^bytes=(\d*)-(\d*)$/.exec(request.headers.get("Range") ?? "");
    if (!range || request.method !== "GET") return new Response(asset.body, { headers });

    // Without a length to check the range against, serve the whole file, which is valid.
    const size = Number(asset.headers.get("Content-Length"));
    if (!Number.isSafeInteger(size) || size <= 0) return new Response(asset.body, { headers });
    const [, first, last] = range;
    const start = first === "" ? Math.max(0, size - Number(last)) : Number(first);
    const end = first === "" || last === "" ? size - 1 : Math.min(Number(last), size - 1);
    if ((first === "" && last === "") || start > end) {
      return new Response(null, { status: 416, headers: { "Content-Range": `bytes */${size}` } });
    }
    headers.set("Content-Range", `bytes ${start}-${end}/${size}`);
    headers.set("Content-Length", String(end - start + 1));
    // A streamed body loses its Content-Length, so the slice goes through a stream that
    // keeps it.
    const fixed = new FixedLengthStream(end - start + 1);
    asset.body.pipeThrough(slice(start, end + 1)).pipeTo(fixed.writable);
    return new Response(fixed.readable, { status: 206, headers });
  },
};
