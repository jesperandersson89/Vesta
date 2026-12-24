/** This package's version. Must equal `version` in package.json (checked by tests and check-version.ps1). */
export const SDK_VERSION = "0.7.0";

/**
 * The wire protocol version. A relay serves every client that is not newer than itself; it is raised only
 * for changes an older relay cannot ignore.
 */
export const PROTOCOL_VERSION = 1;

export const PROTOCOL_VERSION_MISMATCH = "PROTOCOL_VERSION_MISMATCH";

/** Explains why a client cannot use an older relay. Version 0 means none was sent. */
export function describeVersionMismatch(relay: number, client: number): string {
    return `The relay speaks protocol version ${relay}, but the client needs ${client}. Upgrade the relay.`;
}
