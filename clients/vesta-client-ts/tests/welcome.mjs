// The WELCOME fields every relay sends, for tests that script one. Spread it and add what the test is about.

import { PROTOCOL_VERSION } from "../dist/index.js";

export const WELCOME = {
    type: "WELCOME",
    protocolVersion: PROTOCOL_VERSION,
    features: [],
    epoch: "scripted",
    latestSequences: {},
    privateChannels: [],
};
