// Paperang P2 Direct : fonctionnement hors ligne et réception des partages Android.
const APP = 'pp2-app-v1';
const LIBS = 'pp2-libs-v1';
const SHARE = 'pp2-share';
const ASSETS = ['./', './index.html', './manifest.json', './icon-192.png', './icon-512.png'];

self.addEventListener('install', e => {
  e.waitUntil(caches.open(APP).then(c => c.addAll(ASSETS)).then(() => self.skipWaiting()));
});

self.addEventListener('activate', e => {
  e.waitUntil(
    caches.keys()
      .then(keys => Promise.all(keys.filter(k => ![APP, LIBS, SHARE].includes(k)).map(k => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

async function receiveShare(request) {
  const form = await request.formData();
  const file = form.get('file');
  const text = [form.get('title'), form.get('text')].filter(Boolean).join('\n');
  const c = await caches.open(SHARE);
  await c.delete('shared-file');
  await c.delete('shared-text');
  if (file && typeof file !== 'string' && file.size) {
    await c.put('shared-file', new Response(file, {headers: {
      'content-type': file.type || 'application/octet-stream',
      'x-name': encodeURIComponent(file.name || 'partage')
    }}));
  } else if (text) {
    await c.put('shared-text', new Response(text, {headers: {'content-type': 'text/plain;charset=utf-8'}}));
  }
  return Response.redirect(new URL('./#partage', self.registration.scope).href, 303);
}

self.addEventListener('fetch', e => {
  const req = e.request, url = new URL(req.url);
  if (req.method === 'POST' && url.origin === location.origin && url.pathname.endsWith('/share')) {
    e.respondWith(receiveShare(req));
    return;
  }
  if (req.method !== 'GET') return;
  if (url.origin === location.origin) {
    // Réseau d'abord (pour recevoir les mises à jour), cache si hors ligne.
    e.respondWith(
      fetch(req).then(res => {
        if (res.ok) { const copy = res.clone(); caches.open(APP).then(c => c.put(req, copy)); }
        return res;
      }).catch(() => caches.match(req, {ignoreSearch: true}).then(r => r || caches.match('./index.html')))
    );
  } else if (/cdnjs\.cloudflare\.com|fonts\.(googleapis|gstatic)\.com/.test(url.hostname)) {
    // Lecteur PDF et polices : cache d'abord.
    e.respondWith(
      caches.match(req).then(hit => hit || fetch(req).then(res => {
        const copy = res.clone(); caches.open(LIBS).then(c => c.put(req, copy)); return res;
      }))
    );
  }
});
