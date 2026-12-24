export type {
    SocketFactory,
    VestaConnectionEvents,
    VestaConnectionOptions,
    VestaSocket,
} from "./connection.js";
export { remapChannel, setRelayPickerEnabled, VestaConnection } from "./connection.js";
export { PROTOCOL_VERSION, SDK_VERSION } from "./version.js";
export { createEvent } from "./events.js";
export { loadIdentityFile, loadOrCreateIdentity, VestaIdentity } from "./identity.js";
export type { SerializedIdentity } from "./identity.js";
export {
    exportIdentity,
    IdentityBackupError,
    importIdentity,
    RecoveryPhraseError,
    recoveryPhraseFromSeed,
    RelayBackup,
    seedFromRecoveryPhrase,
} from "./backup.js";
export type { IdentityBackupOptions } from "./backup.js";
export {
    ChannelCryptoError,
    ChannelKeyPair,
    decryptPayload,
    encryptPayload,
    ENVELOPE_VERSION,
    generateChannelKey,
    isEnvelope,
    KEY_BYTES,
    NONCE_BYTES,
    openKey,
    readEpoch,
    sealKey,
} from "./channel-crypto.js";
export type { ChannelKey, EncryptedEnvelope, SealedChannelKey } from "./channel-crypto.js";
export { openSealed, seal } from "./sealing.js";
export type { SealedBox } from "./sealing.js";
export { combineShares, SHAMIR_MAX_SHARES, ShamirShare, splitSecret } from "./shamir.js";
export {
    buildKeyGrant,
    buildKeyRequest,
    KEY_GRANT_EVENT_TYPE,
    KEY_REQUEST_EVENT_TYPE,
    tryParseKeyGrant,
    tryParseKeyRequest,
} from "./channel-key-events.js";
export type { ChannelKeyGrant, ChannelKeyRequest } from "./channel-key-events.js";
export { InMemoryChannelKeyStore, LocalStorageChannelKeyStore } from "./channel-key-store.js";
export type { ChannelKeyStore } from "./channel-key-store.js";
export { EncryptedChannel } from "./encrypted-channel.js";
export type { DecryptedEvent, EncryptedChannelEvents, EncryptedChannelOptions } from "./encrypted-channel.js";
export {
    ANNOUNCE_EVENT_TYPE,
    buildAnnounce,
    buildLink,
    buildUnlink,
    DeviceGroupProjection,
    deviceGroupChannel,
    generateGroupId,
    isProtocolChannel,
    LINK_EVENT_TYPE,
    PairingPayload,
    PROTOCOL_CHANNEL_PREFIX,
    UNLINK_EVENT_TYPE,
} from "./device-groups.js";
export type {
    DeviceAnnouncePayload,
    DeviceGroup,
    DeviceLinkPayload,
} from "./device-groups.js";
export {
    AppendOnlyLog,
    EventReducer,
    LwwMap,
    LwwMapUpdate,
    LwwRegister,
    SnapshotNotSupportedError,
} from "./projections/index.js";
export type { ProjectionCheckpoint, ProjectionSnapshot } from "./projections/index.js";
export {
    InMemoryProjectionStore,
    LocalStorageProjectionStore,
    restoreProjection,
    saveProjection,
} from "./projection-store.js";
export type { ProjectionStore } from "./projection-store.js";
export { classifyErrorCode, VestaErrorCodes } from "./limits.js";
export type { ErrorClassification, VestaLimitNotice } from "./limits.js";
export {
    buildDescriptorSigningInput,
    FederationClient,
    isDescriptorExpired,
    verifyDescriptor,
} from "./federation.js";
export type { DiscoverableApp, DiscoveredRelay, ServerDescriptor } from "./federation.js";
export { InMemoryClientEventStore } from "./storage.js";
export type { ClientEventStore, OutboxEntry, OutboxStatus } from "./storage.js";
export type { TimelineSegment } from "./sequence-translator.js";
export {
    buildManifestSigningInput,
    InMemoryManifestStore,
    InMemoryPeerCacheStore,
    InMemoryRelayOverrideStore,
    LocalStorageManifestStore,
    LocalStoragePeerCacheStore,
    LocalStorageRelayOverrideStore,
    manifestChannelFor,
    parseRelayOverride,
    RELAY_MANIFEST_EVENT_TYPE,
    RelayDirectory,
    resolveRelayCandidates,
    signManifest,
    verifyManifest,
} from "./relay.js";
export type {
    EscapeFallback,
    ManifestStore,
    PeerCacheStore,
    RelayAttempt,
    RelayEndpoint,
    RelayManifest,
    RelayOverride,
    RelayOverrideStore,
    RelaysExhaustedInfo,
    VestaAppConfig,
} from "./relay.js";
export { RelayRecoverySession } from "./relay-recovery.js";
export type {
    RelayAdoptOptions,
    RelayAdoptResult,
    RelayChoice,
    RelayRecoveryHost,
    RelayRecoveryPhase,
    RelayRecoverySnapshot,
} from "./relay-recovery.js";
export {
    defineRelayPicker,
    mountRelayPickerOverlay,
    UNVERIFIED_RELAY_WARNING,
    VestaRelayPickerElement,
} from "./relay-picker.js";
export {
    base64UrlToBytes,
    bytesToBase64Url,
    buildHelloProofInput,
    buildSigningInput,
    canonicalize,
    computeAppFingerprint,
    deriveClientId,
    normalizeTimestampForSigning,
    signEvent,
    signHelloProof,
    verifyEvent,
} from "./signing.js";
export type {
    AckMessage,
    ChallengeMessage,
    ClientMessage,
    CreateChannelMessage,
    DeleteChannelMessage,
    ErrorMessage,
    EventMessage,
    EventsBatchMessage,
    FetchMessage,
    GrantAccessMessage,
    HelloMessage,
    ProveMessage,
    PublishMessage,
    RegisterAppMessage,
    RevokeAccessMessage,
    SequencedEvent,
    ServerMessage,
    SubscribeMessage,
    UnsubscribeMessage,
    VestaEvent,
    WelcomeMessage,
} from "./types.js";
export { RelayFeatures } from "./types.js";
