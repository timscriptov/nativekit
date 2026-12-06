import {createServer} from "node:http";
import {readFileSync, mkdtempSync, rmSync, writeFileSync} from "node:fs";
import {spawn} from "node:child_process";
import {join, dirname} from "node:path";
import {fileURLToPath} from "node:url";
import assert from "node:assert/strict";

const root = dirname(fileURLToPath(import.meta.url));
const resources = join(root, "../wasmJsMain/resources/nativekit/zip");
const paths = new Map([
    ["/", [join(root, "worker.html"), "text/html"]],
    ["/nativekit-zip.wasm", [process.env.NATIVEKIT_ZIP_WASM, "application/wasm"]],
    ["/nativekit-zip-bindings.mjs", [process.env.NATIVEKIT_ZIP_BINDINGS, "text/javascript"]],
    ...["engine", "worker"].map(name => ["/nativekit-zip-" + name + ".mjs", [join(resources, "nativekit-zip-" + name + ".mjs"), "text/javascript"]]),
]);
const server = createServer((request, response) => {
    const entry = paths.get(request.url);
    if (!entry || !entry[0]) { response.writeHead(404); response.end(); return; }
    response.writeHead(200, {"Content-Type": entry[1], "Cache-Control": "no-store"}); response.end(readFileSync(entry[0]));
});
await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
const profile = mkdtempSync("/home/desktop/.cache/nk-zip-qa-");
let chrome, socket;
const timeout = setTimeout(() => { console.error("ZIP browser test timed out"); chrome?.kill("SIGKILL"); process.exitCode = 1; }, 60000);
try {
    chrome = spawn(process.env.CHROME_BIN ?? "/usr/bin/google-chrome", ["--headless=new", "--no-sandbox", "--disable-dev-shm-usage",
        "--disable-gpu", "--remote-debugging-port=0", "--no-first-run", "--no-default-browser-check", "--user-data-dir=" + profile,
        "about:blank"], {env: {...process.env, TMPDIR: "/home/desktop/.cache/nk-chrome"}, stdio: ["ignore", "ignore", "pipe"]});
    const endpoint = await new Promise((resolve, reject) => {
        let stderr = "";
        chrome.stderr.on("data", bytes => {
            stderr += bytes.toString(); const found = stderr.match(/DevTools listening on (ws:\/\/[^\s]+)/);
            if (found) resolve(found[1]);
        });
        chrome.on("error", reject); chrome.on("exit", code => reject(new Error("Chrome exited " + code + ": " + stderr.slice(-2000))));
    });
    socket = new WebSocket(endpoint);
    await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
    let next = 1;
    const requests = new Map(), events = new Map();
    socket.onmessage = message => {
        const data = JSON.parse(message.data);
        if (data.id) {
            const request = requests.get(data.id); requests.delete(data.id);
            if (data.error) request.reject(new Error(JSON.stringify(data.error))); else request.resolve(data.result);
        } else {
            const key = (data.sessionId ?? "") + ":" + data.method;
            events.get(key)?.(data.params); events.delete(key);
        }
    };
    const call = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
        const id = next++; requests.set(id, {resolve, reject}); socket.send(JSON.stringify({id, method, params, sessionId}));
    });
    const target = await call("Target.createTarget", {url: "about:blank"});
    const {sessionId} = await call("Target.attachToTarget", {targetId: target.targetId, flatten: true});
    await call("Page.enable", {}, sessionId);
    const loaded = new Promise(resolve => events.set(sessionId + ":Page.loadEventFired", resolve));
    await call("Page.navigate", {url: "http://127.0.0.1:" + server.address().port + "/"}, sessionId); await loaded;
    const result = await call("Runtime.evaluate", {expression: "globalThis.finished", awaitPromise: true, returnByValue: true}, sessionId);
    if (result.exceptionDetails) throw new Error(JSON.stringify(result.exceptionDetails));
    const report = result.result.value;
    if (process.env.NATIVEKIT_ZIP_BROWSER_RECEIPT) writeFileSync(process.env.NATIVEKIT_ZIP_BROWSER_RECEIPT, JSON.stringify(report, null, 2) + "\n");
    console.log(JSON.stringify(report)); assert.equal(report?.ok, true);
    await call("Browser.close");
} finally {
    clearTimeout(timeout); socket?.close();
    if (chrome && chrome.exitCode === null) {
        chrome.kill("SIGTERM"); await new Promise(resolve => chrome.once("exit", resolve));
    }
    await new Promise(resolve => server.close(resolve)); rmSync(profile, {recursive: true, force: true});
}
