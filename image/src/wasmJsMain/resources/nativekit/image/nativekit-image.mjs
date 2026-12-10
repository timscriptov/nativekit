// Each sequence has one bounded worker and one Rust decoder handle. Calls are serialized by Kotlin.
export function beginImage(bytes, limits) {
  const worker = new Worker(new URL('./nativekit-image-worker.mjs', import.meta.url), {type: 'module'});
  let serial = 0, closed = false;
  const pending = new Map();
  const fail = error => {
    closed = true;
    for (const [, request] of pending) request.reject(error);
    pending.clear(); worker.terminate();
  };
  worker.onerror = event => fail(new Error(event.message || 'Image worker failed'));
  worker.onmessageerror = () => fail(new Error('Invalid image worker response'));
  worker.onmessage = ({data}) => {
    const request = pending.get(data.id);
    if (!request) return;
    pending.delete(data.id);
    if (data.error) request.reject(new Error(data.error)); else request.resolve(data);
  };
  function call(kind, body = {}, transfer = []) {
    if (closed) return Promise.reject(new Error('Image worker is closed'));
    const id = ++serial;
    return new Promise((resolve, reject) => {
      pending.set(id, {resolve, reject});
      try { worker.postMessage({id, kind, ...body}, transfer); }
      catch (error) { pending.delete(id); reject(error); }
    });
  }
  const promise = (async () => { try {
    const buffer = bytes.slice().buffer;
    const info = await call('open', {buffer, limits}, [buffer]);
    return {
      width: info.width, height: info.height, format: info.format, animated: info.animated,
      async next() { return await call('next'); },
      async close() {
        if (closed) return;
        try { await call('close'); } finally { closed = true; worker.terminate(); }
      },
    };
  } catch (error) { fail(error); throw error; } })();
  return {promise, cancel() { if (!closed) fail(new Error('Image open cancelled')); }};
}
