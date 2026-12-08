// Leave the 30/40-second coroutine test deadlines in control of real device operations.
config.client = config.client || {};
config.client.mocha = {...config.client.mocha, timeout: 45000};
config.browserNoActivityTimeout = 60000;
