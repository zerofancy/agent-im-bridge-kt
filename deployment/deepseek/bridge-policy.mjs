import { configuredPolicy, installPolicy, probeSandbox } from './policy-core.mjs';
import { loadSystem } from './runtime-resolve.mjs';

const { setSandboxMode } = await loadSystem('@deepseek-ai/dsh-sandbox-policy');
const { setApprovalPolicy } = await loadSystem('@deepseek-ai/dsh-user-approval');

export const name = 'bridge-deepseek-policy';
export const inject = ['agents', 'sessions', 'sandbox', 'sandboxPolicy', 'approval', 'tools'];

export async function apply(ctx) {
    const policy = configuredPolicy();
    await probeSandbox(ctx.sandbox, policy);
    const pin = installPolicy(ctx, policy, { setSandboxMode, setApprovalPolicy });
    for (const agent of ctx.agents.list()) {
        await pin(agent);
    }
    ctx.provide('bridgeDeepSeekPolicy', Object.freeze({ version: 1, mode: policy.mode }));
}
