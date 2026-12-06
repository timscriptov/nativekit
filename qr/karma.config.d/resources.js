const assets = process.env.NATIVEKIT_QR_TEST_ASSETS;
if (assets) {
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies["/nativekit/qr/"] = "/absolute" + assets + "/";
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
