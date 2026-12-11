// Makes the page installable as an app. The UI is live (bulbs, websocket), so nothing is cached:
// every request goes to the server, and an offline launch shows a short note instead of a browser error.
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', e => e.waitUntil(self.clients.claim()));
self.addEventListener('fetch', e => {
  if (e.request.mode !== 'navigate') return;
  e.respondWith(fetch(e.request).catch(() => new Response(
    '<meta name="viewport" content="width=device-width"><body style="font:16px system-ui;padding:2em">' +
    'WiZ Screen Sync is not running. Start it (start.command or run.sh) and reload.',
    {headers: {'Content-Type': 'text/html'}})));
});
