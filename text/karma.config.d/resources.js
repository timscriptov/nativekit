const assets = process.env.NATIVEKIT_TEXT_TEST_ASSETS;
const fonts = process.env.NATIVEKIT_FONT_DIRECTORY;
const proof = process.env.NATIVEKIT_TEXT_TEST_PROOF;
if (assets || fonts || proof) {
    if (!assets || !fonts || !proof) throw new Error("Text browser tests require verified source assets and font hashes");
    config.client.nativekitTextGate = JSON.parse(proof);
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.files.push({pattern: fonts + "/*.ttf", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/text/"] = "/absolute" + assets + "/";
    config.proxies["/nativekit/text-test/"] = "/absolute" + fonts + "/";
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
