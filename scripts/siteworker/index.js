// Answers range requests for the site's videos, which Workers static assets serve whole.
// Safari needs ranges to play a video: its first request asks for bytes 0-1 and expects
// just those two back. wrangler.jsonc runs this for the videos only, and every other file
// is served as a plain static asset.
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
    const asset = await env.ASSETS.fetch(request);
    if (asset.status !== 200) return asset;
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
