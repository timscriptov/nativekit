const assets = process.env.NATIVEKIT_WGPU_TEST_ASSETS;
if (assets) {
    // ChromeHeadless adds --disable-gpu. Keep the real browser GPU enabled.
    config.customLaunchers.NativeKitGPU = {base: "Chrome", flags: ["--headless=new", "--remote-debugging-port=0"]};
    config.browsers = ["NativeKitGPU"];
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/renderer/0.1.0-alpha.1/"] = "/absolute" + assets + "/";
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
