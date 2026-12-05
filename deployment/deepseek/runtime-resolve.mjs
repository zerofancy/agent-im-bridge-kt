// Resolve dsh's own npm packages from the host-installed package root.
// The Bridge snapshot no longer bundles node_modules; the launcher points this
// at the system-installed dsh package via BRIDGE_DEEPSEEK_PACKAGE_ROOT.
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';

function anchorUrl() {
    const root = process.env.BRIDGE_DEEPSEEK_PACKAGE_ROOT;
    if (root) {
        return pathToFileURL(root.endsWith('/') ? root : root + '/').href;
    }
    return new URL('./', import.meta.url).href;
}

export const systemRequire = createRequire(anchorUrl());

function resolveSystemPath(name) {
    try {
        return systemRequire.resolve(name);
    } catch (error) {
        if (error?.code !== 'MODULE_NOT_FOUND') {
            throw error;
        }
        const basePackage = systemRequire.resolve('@deepseek-ai/dsh-base/package.json');
        return createRequire(basePackage).resolve(name);
    }
}

export async function loadSystem(name) {
    return import(pathToFileURL(resolveSystemPath(name)).href);
}
