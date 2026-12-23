/** This package's version. Must equal `version` in package.json (checked by tests and check-version.ps1). */
export const SDK_VERSION = "0.5.0";

/**
 * The wire protocol version. A relay and a client only talk to each other when it is equal; it is raised
 * only for changes the other side cannot ignore.
 */
export const PROTOCOL_VERSION = 1;

export const PROTOCOL_VERSION_MISMATCH = "PROTOCOL_VERSION_MISMATCH";

/** Explains a mismatch and says which side has to be upgraded. Version 0 means none was sent. */
export function describeVersionMismatch(relay: number, client: number): string {
    return (
        `The relay speaks protocol version ${relay} and the client version ${client}. ` +
        `Upgrade the ${relay < client ? "relay" : "client"}.`
    );
}
