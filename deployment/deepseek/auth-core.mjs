// Explicit apiKeyEnv profiles take precedence over provider-native auth metadata.
export function providerAuthOf(provider, providers, entry) {
    const profile = providers?.[provider];
    const apiKeyEnv =
        profile !== null && typeof profile === 'object' && !Array.isArray(profile)
            ? profile.apiKeyEnv
            : undefined;
    if (typeof apiKeyEnv === 'string' && apiKeyEnv.length > 0) {
        return { env: [apiKeyEnv] };
    }
    return entry?.nativeAuth;
}

// Only public credential descriptions cross this boundary; no record payload.
export async function describeAuthentication(
    provider,
    credentials,
    { credentialRef, credentialKey, providerAuth } = {},
) {
    if (provider === 'deepseek-official') {
        const info = await credentials.describe(credentialRef('DEEPSEEK_API_KEY'));
        return {
            configured: info.configured,
            ...(info.source === undefined ? {} : { source: info.source }),
            writable: info.writable,
        };
    }
    if (provider === 'openai-codex') {
        const info = await credentials.describeRecord(credentialKey('llm-pi-ai', 'openai-codex'));
        return {
            configured: info.configured,
            ...(info.kind === undefined ? {} : { kind: info.kind }),
            writable: info.writable,
        };
    }
    const envRefs = Array.isArray(providerAuth?.env) ? providerAuth.env : [];
    if (envRefs.length > 0) {
        let last = null;
        for (const name of envRefs) {
            const info = await credentials.describe(credentialRef(name));
            const metadata = {
                configured: info.configured,
                ...(info.source === undefined ? {} : { source: info.source }),
                writable: info.writable,
            };
            if (metadata.configured) {
                return metadata;
            }
            last = metadata;
        }
        if (last !== null) {
            return last;
        }
    }
    if (providerAuth?.oauth) {
        const info = await credentials.describeRecord(credentialKey('llm-pi-ai', provider));
        return {
            configured: info.configured,
            ...(info.kind === undefined ? {} : { kind: info.kind }),
            writable: info.writable,
        };
    }
    throw new Error('BRIDGE_DEEPSEEK_UNSUPPORTED_AUTH_PROVIDER');
}
