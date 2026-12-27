import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'

const coreBrowserOrigin = process.env.VITE_CORE_BROWSER_ORIGIN

// Same-origin browser session: proxy only when a Core origin is configured.
// The browser still never receives access or refresh tokens.
export default defineConfig({
  plugins: [react()],
  server: {
    port: 3000,
    host: '0.0.0.0',
    proxy: coreBrowserOrigin
      ? {
          '/browser': { target: coreBrowserOrigin, changeOrigin: true, secure: true },
          '/oauth2': { target: coreBrowserOrigin, changeOrigin: true, secure: true },
          '/login/oauth2': { target: coreBrowserOrigin, changeOrigin: true, secure: true },
        }
      : undefined,
  },
})
