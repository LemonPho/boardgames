import { defineConfig } from '@vite-pwa/assets-generator/config'

// Generates the app icons (PWA, iOS home screen, browser-tab favicon) in public/ from
// assets-src/app-icon.png, a 1024x1024 square crop of the crowned-skull logo
// (original: docs/pwa/eb987458e6c5cd98b4b20d26e05aad6a.jpg). Run with:
//   npx pwa-assets-generator
// The outputs are committed, so this only needs re-running when the source changes.

// The logo sits on black, so padding and opaque backgrounds are black too.
const background = '#000000'

export default defineConfig({
  headLinkOptions: {
    preset: '2023',
  },
  preset: {
    // The logo is opaque (black background), so these are effectively opaque as well.
    // favicon.ico (48px, multi-size not needed) is the browser-tab icon on desktop.
    transparent: {
      sizes: [192, 512],
      favicons: [[48, 'favicon.ico']],
    },
    // Padding keeps the skull and halo inside Android's round and squircle masks
    // instead of having the spikes cropped.
    maskable: {
      sizes: [512],
      padding: 0.3,
      resizeOptions: { fit: 'contain', background },
    },
    // iOS fills transparent pixels with black, so this one gets a solid background.
    // iOS only rounds the corners (no mask), so the logo can fill the whole square.
    apple: {
      sizes: [180],
      padding: 0,
      resizeOptions: { fit: 'contain', background },
    },
    // Names the manifest and index.html refer to.
    assetName: (type, size) => {
      switch (type) {
        case 'transparent': return `pwa-${size.width}.png`
        case 'maskable': return `pwa-maskable-${size.width}.png`
        case 'apple': return 'apple-touch-icon.png'
      }
    },
  },
  images: ['assets-src/app-icon.png'],
})
