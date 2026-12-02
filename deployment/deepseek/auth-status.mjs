import { describeAuthentication } from './auth-core.mjs';
import { loadSystem } from './runtime-resolve.mjs';

const { Context } = await loadSystem('@deepseek-ai/cordis');
const { default: CredentialsLocal } = await loadSystem('@deepseek-ai/dsh-credentials-local');
const { credentialRef, credentialKey } = await loadSystem('@deepseek-ai/dsh-credentials');
const ctx = new Context();
const fiber = ctx.plugin(CredentialsLocal, { dshHome: process.env.DSH_HOME, watch: false });
try {
    await fiber;
    const info = await describeAuthentication(process.env.BRIDGE_DEEPSEEK_PROVIDER ?? 'deepseek-official',
        ctx.credentials, { credentialRef, credentialKey });
    process.stdout.write(JSON.stringify(info));
} finally {
    await fiber.dispose();
}
