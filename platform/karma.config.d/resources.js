const assets = process.env.NATIVEKIT_HOST_TEST_ASSETS;
if (assets) {
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/"] = "/absolute" + assets + "/nativekit/";
    config.proxies["/fonts/"] = "/absolute" + assets + "/fonts/";
    config.customLaunchers.NativeKitGPU = {base: "Chrome", flags: [
        "--headless=new", "--remote-debugging-port=0", "--enable-unsafe-webgpu", "--enable-unsafe-swiftshader",
        "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--autoplay-policy=no-user-gesture-required",
    ]};
    config.browsers = ["NativeKitGPU"];
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
const mediaAssets = process.env.NATIVEKIT_MEDIA_TEST_ASSETS;
if (mediaAssets) {
    config.files.push({pattern: mediaAssets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/media/"] = "/absolute" + mediaAssets + "/";
}
