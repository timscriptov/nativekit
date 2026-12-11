const assets = process.env.NATIVEKIT_WGPU_TEST_ASSETS;
const proofText = process.env.NATIVEKIT_WGPU_TEST_PROOF;
if (assets || proofText) {
    if (!assets || !proofText) throw new Error("Renderer browser gate requires verified source resources and hashes");
    const proof = JSON.parse(proofText), fs = require("fs"), path = require("path"), crypto = require("crypto");
    if (!path.isAbsolute(assets) || proof.resourcePath !== "nativekit/renderer/0.1.0-alpha.1/" ||
        !proof.assets || Object.keys(proof.assets).length > 64 || !Array.isArray(proof.functions))
        throw new Error("Invalid Renderer browser source proof");
    for (const [name, expected] of Object.entries(proof.assets)) {
        if (!name || name.includes("\\") || name.split("/").some(part => !part || part === "." || part === "..") || !/^[a-f0-9]{64}$/.test(expected))
            throw new Error("Unsafe Renderer browser resource proof");
        const file = path.join(assets, name), stat = fs.lstatSync(file);
        if (!stat.isFile() || stat.isSymbolicLink() || stat.size > 8 * 1024 * 1024 ||
            crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex") !== expected)
            throw new Error("Renderer staged resource checksum mismatch");
    }
    config.client = config.client || {};
    config.client.nativekitRendererGate = proof;
    config.files.push({pattern: assets + "/**/*", watched: false, included: false, served: true, nocache: true});
    config.proxies = config.proxies || {};
    config.proxies["/nativekit/renderer/0.1.0-alpha.1/"] = "/absolute" + assets + "/";
    config.mime = {...config.mime, "application/javascript": ["mjs"]};
    // ChromeHeadless adds --disable-gpu; this gate requires the actual browser GPU APIs.
    config.customLaunchers = {...config.customLaunchers, NativeKitGPU: {base: "Chrome", flags: [
        "--headless=new", "--remote-debugging-port=0", "--enable-unsafe-webgpu", "--enable-unsafe-swiftshader"
    ]}};
    config.browsers = ["NativeKitGPU"];
    config.browserNoActivityTimeout = 60000;
    config.client.mocha = {...config.client.mocha, timeout: 30000};
}
