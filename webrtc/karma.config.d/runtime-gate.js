// Test-only local module route. The tested bytes must come from the fresh resources JAR.
const rtcAssets = process.env.NATIVEKIT_WEBRTC_TEST_ASSETS;
const rtcExpectedSha = process.env.NATIVEKIT_WEBRTC_TEST_RESOURCE_SHA256;
if (rtcAssets || rtcExpectedSha) {
if (!rtcAssets || !rtcExpectedSha) throw new Error("WebRTC gate requires staged resources and a module SHA-256");
const rtcFs = require("fs"), rtcCrypto = require("crypto");
const rtcModule = rtcAssets + "/nativekit/webrtc/nativekit-webrtc.mjs";
if (rtcCrypto.createHash("sha256").update(rtcFs.readFileSync(rtcModule)).digest("hex") !== rtcExpectedSha)
    throw new Error("WebRTC staged browser module checksum mismatch");
config.files.push({pattern: rtcAssets + "/**/*", watched: false, included: false, served: true, nocache: true});
config.proxies = config.proxies || {};
config.proxies["/nativekit/webrtc/"] = "/absolute" + rtcAssets + "/nativekit/webrtc/";
config.mime = {...config.mime, "application/javascript": ["mjs"]};
config.customLaunchers = {...config.customLaunchers, NativeKitWebRtcHeadless: {base: "ChromeHeadless", flags: [
    "--no-sandbox", "--autoplay-policy=no-user-gesture-required", "--mute-audio",
    "--disable-background-timer-throttling", "--disable-renderer-backgrounding",
    "--disable-features=WebRtcHideLocalIpsWithMdns"
]}};
config.browsers = ["NativeKitWebRtcHeadless"];
config.client = config.client || {};
config.client.mocha = {...config.client.mocha, timeout: 240000};
config.browserNoActivityTimeout = 240000;
config.browserDisconnectTimeout = 20000;
if (process.env.NATIVEKIT_WEBRTC_TRACE === "1") {
    const script = process.env.NATIVEKIT_WEBRTC_TRACE_FILE;
    if (!script || !rtcFs.existsSync(script)) throw new Error("WebRTC trace requires NATIVEKIT_WEBRTC_TRACE_FILE");
    config.files.unshift({pattern: script, watched: false, included: true, served: true});
}
}
