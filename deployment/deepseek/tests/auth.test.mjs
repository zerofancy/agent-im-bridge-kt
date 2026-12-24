import assert from 'node:assert/strict';
import { test } from 'node:test';
import { describeAuthentication, providerAuthOf } from '../auth-core.mjs';

const references = {
    credentialRef: (name) => name,
    credentialKey: (scope, name) => `${scope}/${name}`,
};

test('DeepSeek authentication describes only its managed key reference', async () => {
    const result = await describeAuthentication('deepseek-official', {
        async describe(reference) {
            assert.equal(reference, 'DEEPSEEK_API_KEY');
            return { configured: true, source: 'file', writable: true, value: 'must not escape' };
        },
        readRecord() { throw new Error('must not read credential payload'); },
    }, references);
    assert.deepEqual(result, { configured: true, source: 'file', writable: true });
});

test('Codex subscription authentication describes a scoped OAuth record without reading it', async () => {
    const result = await describeAuthentication('openai-codex', {
        async describeRecord(key) {
            assert.equal(key, 'llm-pi-ai/openai-codex');
            return { configured: true, kind: 'grant', writable: true, payload: 'must not escape' };
        },
        describe() { throw new Error('must not fall back to an unrelated API key'); },
        readRecord() { throw new Error('must not read credential payload'); },
    }, references);
    assert.deepEqual(result, { configured: true, kind: 'grant', writable: true });
});

test('catalog pi-ai API-key provider describes its managed key reference', async () => {
    const result = await describeAuthentication('xiaomi', {
        async describe(reference) {
            assert.equal(reference, 'XIAOMI_API_KEY');
            return { configured: true, source: 'file', writable: true, value: 'must not escape' };
        },
        readRecord() { throw new Error('must not read credential payload'); },
    }, { ...references, providerAuth: { env: ['XIAOMI_API_KEY'], oauth: false } });
    assert.deepEqual(result, { configured: true, source: 'file', writable: true });
});

test('explicit provider profiles derive their credential reference before native auth', () => {
    const providers = {
        'arkcli-agent-plan': { apiKeyEnv: 'ARKCLI_CUSTOM_API_KEY' },
        xiaomi: {},
    };
    assert.deepEqual(
        providerAuthOf('arkcli-agent-plan', providers, { declared: true }),
        { env: ['ARKCLI_CUSTOM_API_KEY'] },
    );
    assert.deepEqual(
        providerAuthOf('arkcli-agent-plan', providers, { nativeAuth: { env: ['OTHER'] } }),
        { env: ['ARKCLI_CUSTOM_API_KEY'] },
    );
    assert.deepEqual(
        providerAuthOf('xiaomi', providers, { nativeAuth: { env: ['XIAOMI_API_KEY'], oauth: false } }),
        { env: ['XIAOMI_API_KEY'], oauth: false },
    );
    assert.equal(providerAuthOf('unknown', {}, undefined), undefined);
});

test('missing Codex login remains unconfigured and unsupported providers fail closed', async () => {
    const result = await describeAuthentication('openai-codex', {
        async describeRecord() { return { configured: false, writable: true }; },
    }, references);
    assert.deepEqual(result, { configured: false, writable: true });
    await assert.rejects(describeAuthentication('unknown', {}, references), /UNSUPPORTED_AUTH_PROVIDER/);
});
