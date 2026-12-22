/**
 * Handles short links made in demo mode: #/go/<code>?u=<base64url target>.
 * The target URL is in the link itself, so the link works on any device.
 * Returns true when a redirect was started.
 */
export function handleDemoRedirect(): boolean {
  const match = window.location.hash.match(/^#\/go\/([^?]+)(?:\?(.*))?$/);
  if (!match) {
    return false;
  }
  const params = new URLSearchParams(match[2] ?? '');
  const encoded = params.get('u');
  if (!encoded) {
    return false;
  }
  try {
    const base64 = encoded.replace(/-/g, '+').replace(/_/g, '/');
    const padded = base64 + '='.repeat((4 - (base64.length % 4)) % 4);
    const target = atob(padded);
    const url = new URL(target);
    if (url.protocol !== 'http:' && url.protocol !== 'https:') {
      return false;
    }
    window.location.replace(url.href);
    return true;
  } catch {
    return false;
  }
}
