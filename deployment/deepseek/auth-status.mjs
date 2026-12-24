import { describeAuthentication, providerAuthOf } from './auth-core.mjs';
import { loadSystem } from './runtime-resolve.mjs';

const { Context } = await loadSystem('@deepseek-ai/cordis');
const { default: CredentialsLocal } = await loadSystem('@deepseek-ai/dsh-credentials-local');
const { credentialRef, credentialKey } = await loadSystem('@deepseek-ai/dsh-credentials');
const provider = process.env.BRIDGE_DEEPSEEK_PROVIDER ?? 'deepseek-official';
const providers = JSON.parse(process.env.BRIDGE_DEEPSEEK_PI_AI_PROVIDERS || '{}');
if (providers === null || typeof providers !== 'object' || Array.isArray(providers)) {
    throw new Error('BRIDGE_DEEPSEEK_PROVIDER_PROFILES_INVALID');
}
const credentialsConfig = process.env.BRIDGE_DEEPSEEK_CREDENTIALS_PATH
    ? { path: process.env.BRIDGE_DEEPSEEK_CREDENTIALS_PATH, watch: false }
    : { dshHome: process.env.DSH_HOME, watch: false };
const ctx = new Context();
await ctx.plugin(CredentialsLocal, credentialsConfig);
let providerAuth;
try {
    if (provider !== 'deepseek-official' && provider !== 'openai-codex') {
        const { default: Llm } = await loadSystem('@deepseek-ai/dsh-llm');
        const PiAi = await loadSystem('@deepseek-ai/dsh-llm-pi-ai');
        await ctx.plugin(Llm);
        await ctx.plugin(PiAi, { providers });
        const entry = ctx.llm.listConfigurableProviders().find((item) => item.provider === provider);
        providerAuth = providerAuthOf(provider, providers, entry);
    }
    const info = await describeAuthentication(provider, ctx.credentials, {
        credentialRef,
        credentialKey,
        providerAuth,
    });
    process.stdout.write(JSON.stringify(info));
} finally {
    await ctx.fiber.dispose();
}
