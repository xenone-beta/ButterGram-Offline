"use strict";
window.localCall = (() => {
  let seq = 0;
  const pending = new Map(),
    bridge = window.ButterLocal;
  if (bridge)
    bridge.onmessage = (event) => {
      const [id, result] = JSON.parse(event.data),
        entry = pending.get(id);
      if (entry) {
        clearTimeout(entry.timer);
        pending.delete(id);
        entry.resolve(result);
      }
    };
  return async (path, body = {}, raw, query = "") => {
    if (!bridge) throw Error("Для мини-приложений нужен Android WebView с поддержкой WebMessageListener");
    const req = { id: ++seq, path, body: JSON.stringify(body || {}), query };
    if (raw) {
      const bytes = new Uint8Array(raw);
      if (bytes.length > 12 * 1024 * 1024) throw Error("Максимальный размер файла — 12 МБ");
      let str = "";
      for (let i = 0; i < bytes.length; i += 16384)
        str += String.fromCharCode(...bytes.subarray(i, i + 16384));
      req.raw = btoa(str);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pending.delete(req.id);
        reject(Error("Проверьте результат операции перед повтором"));
      }, 45000);
      pending.set(req.id, { resolve, timer });
      bridge.postMessage(JSON.stringify(req));
    });
  };
})();
