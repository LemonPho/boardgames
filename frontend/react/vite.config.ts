import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'
import { VitePWA } from 'vite-plugin-pwa'


// https://vite.dev/config/
export default defineConfig({
  plugins: [
    react(),
    tailwindcss(),
    VitePWA({
      // Auto-update: a new deploy's service worker takes over and the page reloads onto
      // it. Deploys don't happen mid-game, so there's no prompt. The plugin injects the
      // registration script itself (injectRegister defaults to 'auto').
      registerType: 'autoUpdate',
      manifest: {
        name: 'Boardgames',
        short_name: 'Boardgames',
        description: 'Score tracker for in-person board games',
        start_url: '/',
        scope: '/',
        display: 'standalone',
        orientation: 'portrait',
        // LayoutPage's bg-gray-50, which is what the splash screen shows.
        background_color: '#f9fafb',
        // The dark primary buttons (neutral-900).
        theme_color: '#ffffff',
        icons: [
          { src: '/pwa-192.png', sizes: '192x192', type: 'image/png' },
          { src: '/pwa-512.png', sizes: '512x512', type: 'image/png' },
          { src: '/pwa-maskable-512.png', sizes: '512x512', type: 'image/png', purpose: 'maskable' },
        ],
      },
      workbox: {
        // Precache only the built app shell: JS/CSS, index.html, icons and card images.
        globPatterns: ['**/*.{js,css,html,svg,png,webp}'],
        navigateFallback: '/index.html',
        // Never answer these with the cached shell: live game data must always
        // come from the server.
        navigateFallbackDenylist: [/^\/api\//, /^\/auth\//, /^\/ws\//],
        // Deliberately empty: nothing outside the precache is cached, so API,
        // auth and SockJS requests pass straight through to the network.
        runtimeCaching: [],
      },
    }),
  ],
  server: {
    proxy: {
      "/api": {
        target: "http://localhost:8080",
      },
      "/auth": {
        target: "http://localhost:8080",
      },
      "/ws": {
        target: "http://localhost:8080",
        ws: true,
      }
    },
  },
  define: {
    global: 'globalThis'
  }
})
