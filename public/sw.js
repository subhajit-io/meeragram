const CACHE = "meeragram-v27";
const ASSETS = [
  "/",
  "/protocol/microPacket.mjs",
  "/protocol/crypto.mjs",
  "/manifest.webmanifest",
  "/icon.svg",
];

self.addEventListener("install", (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(ASSETS)));
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches
      .keys()
      .then((keys) => Promise.all(keys.filter((k) => k !== CACHE).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  if (event.request.method !== "GET") return;
  const url = new URL(event.request.url);
  if (
    url.pathname === "/events" ||
    url.pathname === "/inbox-events" ||
    url.pathname === "/health" ||
    url.pathname === "/version" ||
    url.pathname === "/users" ||
    url.pathname === "/pubkey" ||
    url.pathname === "/sw.js"
  ) {
    return;
  }

  // Navigation requests always fall back to cached "/" so opening the app offline never hangs
  if (event.request.mode === "navigate") {
    event.respondWith(
      caches.match("/", { ignoreSearch: true }).then((cached) => cached || fetch(event.request))
    );
    return;
  }

  // Cache-first for versioned shell assets to avoid redundant network revalidation
  event.respondWith(
    caches.match(event.request, { ignoreSearch: true }).then((cached) => {
      if (cached) return cached;
      return fetch(event.request).then((res) => {
        if (res && res.ok) {
          const copy = res.clone();
          caches.open(CACHE).then((cache) => cache.put(event.request, copy));
        }
        return res;
      });
    })
  );
});

self.addEventListener("sync", (event) => {
  if (event.tag === "meeragram-sync") {
    event.waitUntil(
      self.clients.matchAll({ type: "window" }).then((clients) => {
        for (const client of clients) {
          client.postMessage({ type: "bg-sync" });
        }
      })
    );
  }
});

self.addEventListener("notificationclick", (event) => {
  event.notification.close();
  event.waitUntil(
    self.clients.matchAll({ type: "window", includeUncontrolled: true }).then((clients) => {
      if (clients.length > 0) return clients[0].focus();
      return self.clients.openWindow("/");
    })
  );
});
