const assets = process.env.NATIVEKIT_HOST_TEST_ASSETS;
const proofText = process.env.NATIVEKIT_HOST_TEST_PROOF;
if (assets || proofText) {
    if (!assets || !proofText) throw new Error("Browser host gate requires verified current source resources and hashes");
    const proof = JSON.parse(proofText), fs = require("fs"), path = require("path"), crypto = require("crypto");
    if (!path.isAbsolute(assets) || !Array.isArray(proof.components) || proof.components.length !== 3 || !proof.fonts)
        throw new Error("Invalid browser host source resource proof");
    let total = 0;
    function checkFile(name, expected, maximum) {
        if (!name || name.includes("\\") || name.split("/").some(part => !part || part === "." || part === "..") || !/^[a-f0-9]{64}$/.test(expected))
            throw new Error("Unsafe browser host resource proof");
        const file = path.join(assets, name), stat = fs.lstatSync(file);
        total += stat.size;
        if (!stat.isFile() || stat.isSymbolicLink() || stat.size > maximum || total > 128 * 1024 * 1024 ||
            crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex") !== expected)
            throw new Error("Browser host staged resource checksum mismatch");
    }
    for (const component of proof.components) {
        const prefixes = {rhi: "nativekit/renderer/0.1.0-alpha.1/", text: "nativekit/text/", image: "nativekit/image/"};
        if (!Object.hasOwn(prefixes, component.name) || component.prefix !== prefixes[component.name] || !component.assets ||
            Object.keys(component.assets).length > 64 || !Array.isArray(component.functions)) throw new Error("Invalid browser host component proof");
        for (const [name, hash] of Object.entries(component.assets)) checkFile(component.prefix + name, hash, 16 * 1024 * 1024);
    }
    for (const [name, hash] of Object.entries(proof.fonts)) checkFile("fonts/" + name, hash, 32 * 1024 * 1024);
    config.client = config.client || {};
    config.client.nativekitHostGate = proof;
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies = config.proxies || {};
    config.proxies["/nativekit/"] = "/absolute" + assets + "/nativekit/";
    config.proxies["/fonts/"] = "/absolute" + assets + "/fonts/";
    config.mime = {...config.mime, "application/javascript": ["mjs"]};
    config.customLaunchers = {...config.customLaunchers, NativeKitGPU: {base: "Chrome", flags: [
        "--headless=new", "--remote-debugging-port=0", "--enable-unsafe-webgpu", "--enable-unsafe-swiftshader",
        "--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--autoplay-policy=no-user-gesture-required"
    ]}};
    config.browsers = ["NativeKitGPU"];
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
