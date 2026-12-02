/**
 * Shamir secret sharing over GF(256) (PLANNING #35, Feature K): split a secret into `n` shares so that any `k`
 * of them rebuild it and `k − 1` reveal nothing. Byte-compatible with the C# `Shamir`, `shamir.py` and the
 * Kotlin `Shamir`; vectors in `tests/shamir.test.mjs`.
 *
 * - Field GF(2^8) with the AES polynomial x^8 + x^4 + x^3 + x + 1 (0x11B).
 * - Each secret byte s gets its own polynomial f(x) = s + c1·x + … + c(k−1)·x^(k−1); share x (1..n) holds f(x).
 * - A share's byte form is `index || value`.
 *
 * `combineShares` cannot tell whether it got enough shares: fewer than `k` give a wrong secret, not an error.
 * Authenticate what the secret protects (e.g. AES-GCM under it) to detect that.
 */

export const SHAMIR_MAX_SHARES = 255;

/** One share: its x coordinate `index` (1..255) and one byte of f(index) per secret byte. */
export class ShamirShare {
    constructor(
        readonly index: number,
        readonly value: Uint8Array,
    ) {}

    /** `index || value`. */
    toBytes(): Uint8Array {
        const out = new Uint8Array(this.value.length + 1);
        out[0] = this.index;
        out.set(this.value, 1);
        return out;
    }

    /** Parse `toBytes` output; throws if it is malformed. */
    static fromBytes(data: Uint8Array): ShamirShare {
        if (data.length < 2) throw new Error("A Shamir share has an index byte and at least one value byte.");
        if (data[0] === 0) throw new Error("A Shamir share index must be 1..255.");
        return new ShamirShare(data[0], data.slice(1));
    }
}

/**
 * Split `secret` into `shares` shares (indices 1..shares), any `threshold` of which rebuild it. `coefficients` is
 * random unless pinned (tests, vectors): `secret.length * (threshold − 1)` bytes, where secret byte i uses
 * `coefficients[i*(k−1) .. (i+1)*(k−1))` as c1..c(k−1).
 */
export function splitSecret(secret: Uint8Array, shares: number, threshold: number, coefficients?: Uint8Array): ShamirShare[] {
    if (secret.length === 0) throw new Error("Secret must not be empty.");
    if (!Number.isInteger(shares) || !Number.isInteger(threshold) || threshold < 1 || threshold > shares || shares > SHAMIR_MAX_SHARES) {
        throw new Error(`Need 1 <= threshold <= shares <= ${SHAMIR_MAX_SHARES}, got threshold=${threshold}, shares=${shares}.`);
    }
    const degree: number = threshold - 1;
    const coef: Uint8Array = coefficients ?? globalThis.crypto.getRandomValues(new Uint8Array(secret.length * degree));
    if (coef.length !== secret.length * degree) throw new Error(`Coefficients must be ${secret.length * degree} bytes.`);
    const result: ShamirShare[] = [];
    for (let x = 1; x <= shares; x++) {
        const value = new Uint8Array(secret.length);
        for (let i = 0; i < secret.length; i++) {
            // Horner's rule from the highest coefficient down to the secret byte.
            let y = 0;
            for (let j = degree - 1; j >= 0; j--) y = mul(y, x) ^ coef[i * degree + j];
            value[i] = mul(y, x) ^ secret[i];
        }
        result.push(new ShamirShare(x, value));
    }
    return result;
}

/** Rebuild the secret (Lagrange interpolation at x = 0). Give at least the threshold number of shares. */
export function combineShares(shares: readonly ShamirShare[]): Uint8Array {
    if (shares.length === 0) throw new Error("Need at least one share.");
    const length: number = shares[0].value.length;
    const indices = new Set<number>();
    for (const share of shares) {
        if (!Number.isInteger(share.index) || share.index < 1 || share.index > SHAMIR_MAX_SHARES) {
            throw new Error("A Shamir share index must be 1..255.");
        }
        if (indices.has(share.index)) throw new Error(`Duplicate share index ${share.index}.`);
        if (share.value.length !== length || length === 0) throw new Error("All shares must have the same non-zero length.");
        indices.add(share.index);
    }
    const secret = new Uint8Array(length);
    for (const share of shares) {
        // Lagrange basis at 0: prod(xj / (xj - xi)); subtraction is XOR in GF(2^8).
        let numerator = 1;
        let denominator = 1;
        for (const other of shares) {
            if (other.index === share.index) continue;
            numerator = mul(numerator, other.index);
            denominator = mul(denominator, other.index ^ share.index);
        }
        const basis: number = mul(numerator, inverse(denominator));
        for (let i = 0; i < length; i++) secret[i] ^= mul(share.value[i], basis);
    }
    return secret;
}

// Branch-free shift-and-add, so the time does not depend on the secret bytes.
function mul(a: number, b: number): number {
    let result = 0;
    for (let i = 0; i < 8; i++) {
        result ^= -(b & 1) & a;
        a = ((a << 1) ^ (-(a >> 7) & 0x11b)) & 0xff;
        b >>= 1;
    }
    return result & 0xff;
}

// a^254 = a^-1 in GF(2^8) (a != 0).
function inverse(a: number): number {
    let result = 1;
    let power: number = a;
    for (let exponent = 254; exponent !== 0; exponent >>= 1) {
        if (exponent & 1) result = mul(result, power);
        power = mul(power, power);
    }
    return result;
}
