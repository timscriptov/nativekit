const assets = process.env.NATIVEKIT_ZIP_TEST_ASSETS;
if (assets) {
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/zip/"] = "/absolute" + assets + "/";
    config.proxies["/nativekit-zip-test/"] = "/absolute" + assets + "/";
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
