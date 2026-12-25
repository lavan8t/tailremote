const CACHE_NAME = 'tailremote-pwa-v2';
const APP_SHELL = [
  '/',
  '/index.html',
  '/style.css',
  '/viewer.webmanifest',
  '/icon.svg',
  '/icon-180.png',
  '/icon-192.png',
  '/icon-512.png',
  '/app.js',
  '/api.js',
  '/codec.js',
  '/display-mode.js',
  '/display-switcher.js',
  '/i18n.js',
  '/input.js',
  '/input-sender.js',
  '/input-soft-keyboard.js',
  '/input-touch.js',
  '/mobile-ui.js',
  '/overlay.js',
  '/panel-stream.js',
  '/panels.js',
  '/presentation-watchdog.js',
  '/session.js',
  '/transfer.js',
  '/transfer-clipboard.js',
  '/transfer-queue.js',
  '/zoom.js',
];

self.addEventListener('install', (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME)
      .then((cache) => cache.addAll(APP_SHELL))
      .then(() => self.skipWaiting())
      .catch(() => self.skipWaiting())
  );
});

self.addEventListener('activate', (event) => {
  event.waitUntil(
    caches.keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE_NAME).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener('fetch', (event) => {
  const req = event.request;
  if (req.method !== 'GET') return;
  const url = new URL(req.url);
  if (url.origin !== self.location.origin) return;

  // Never cache signaling API or auth token redirects.
  if (url.pathname.startsWith('/api/') || url.pathname.startsWith('/T/') || url.pathname.startsWith('/t/')) {
    return;
  }

  // Network-first for HTML navigations so auth/status stay fresh.
  if (req.mode === 'navigate' || url.pathname === '/' || url.pathname === '/index.html') {
    event.respondWith(
      fetch(req)
        .then((resp) => {
          if (resp.ok) {
            const copy = resp.clone();
            caches.open(CACHE_NAME).then((cache) => cache.put('/index.html', copy));
          }
          return resp;
        })
        .catch(() => caches.match('/index.html'))
    );
    return;
  }

  // Stale-while-revalidate for static assets.
  event.respondWith(
    caches.match(req).then((cached) => {
      const networkFetch = fetch(req)
        .then((resp) => {
          if (resp.ok) {
            const copy = resp.clone();
            caches.open(CACHE_NAME).then((cache) => cache.put(req, copy));
          }
          return resp;
        })
        .catch(() => cached);
      return cached || networkFetch;
    })
  );
});
