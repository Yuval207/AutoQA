import { defineConfig } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig({
  plugins: [react()],
  server: {
    port: 5173,
    proxy: {
      '/api': {
        target: 'http://localhost:8081',
        changeOrigin: true,
        configure: (proxy) => {
          proxy.on('error', (err, _req, res) => {
            const code = (err as NodeJS.ErrnoException)?.code;
            console.warn(
              code === 'ECONNREFUSED'
                ? '[vite] Backend not ready yet (http://localhost:8081)'
                : `[vite] Proxy error: ${err.message}`
            );
            if (res && 'writeHead' in res && !res.headersSent) {
              res.writeHead(503, { 'Content-Type': 'application/json' });
              res.end(JSON.stringify({
                message: 'Backend server is starting up on port 8081. Please wait a few seconds and retry.',
              }));
            }
          });
        },
      },
    },
  },
});
