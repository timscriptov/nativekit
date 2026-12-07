config.customLaunchers.NativeKitCapture = {
    base: "ChromeHeadless",
    flags: ["--use-fake-device-for-media-stream", "--use-fake-ui-for-media-stream", "--autoplay-policy=no-user-gesture-required"],
};
config.browsers = ["NativeKitCapture"];
