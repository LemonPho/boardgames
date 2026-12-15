import { defineConfig } from '@vite-pwa/assets-generator/config'

// Generates the PWA icons in public/ from the favicon. Run with:
//   npx pwa-assets-generator
// The PNGs are committed, so this only needs re-running when favicon.svg changes.

// Same as the manifest's background_color (LayoutPage's bg-gray-50), so the
// opaque icons blend into the splash screen.
const background = '#f9fafb'

export default defineConfig({
  headLinkOptions: {
    preset: '2023',
  },
  preset: {
    // No favicon.ico: index.html already links the SVG favicon.
    transparent: {
      sizes: [192, 512],
      favicons: [],
    },
    // 20% padding on each side keeps the logo inside Android's round and
    // squircle masks instead of having its corners cropped.
    maskable: {
      sizes: [512],
      padding: 0.4,
      resizeOptions: { fit: 'contain', background },
    },
    // iOS fills transparent pixels with black, so this one gets a solid background.
    apple: {
      sizes: [180],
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
  images: ['public/favicon.svg'],
})
