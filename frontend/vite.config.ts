import { fileURLToPath, URL } from 'node:url';
import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const apiProxyTarget = env.DEV_API_PROXY_TARGET || 'http://127.0.0.1:8081';

  return {
    plugins: [react(), tailwindcss()],
    build: {
      rolldownOptions: {
        output: {
          codeSplitting: {
            groups: [
              {
                name: 'vendor-react',
                test: /node_modules[\\/](react|react-dom|scheduler)[\\/]/,
                priority: 30,
              },
              {
                name: 'vendor-router-query',
                test: /node_modules[\\/](react-router|@tanstack[\\/]react-query)[\\/]/,
                priority: 20,
              },
              {
                name: 'vendor-ui',
                test: /node_modules[\\/](@radix-ui|lucide-react)[\\/]/,
                priority: 10,
              },
            ],
          },
        },
      },
    },
    resolve: {
      alias: {
        '@': fileURLToPath(new URL('./src', import.meta.url)),
      },
    },
    server: {
      host: '127.0.0.1',
      port: 5173,
      strictPort: true,
      proxy: {
        '/api': {
          target: apiProxyTarget,
          changeOrigin: true,
          xfwd: true,
          ws: false,
        },
        '/oauth2': {
          target: apiProxyTarget,
          changeOrigin: true,
          xfwd: true,
          ws: false,
        },
        '/login/oauth2': {
          target: apiProxyTarget,
          changeOrigin: true,
          xfwd: true,
          ws: false,
        },
        '/logout': {
          target: apiProxyTarget,
          changeOrigin: true,
          xfwd: true,
          ws: false,
        },
        '/dev-auth': {
          target: apiProxyTarget,
          changeOrigin: true,
          ws: false,
        },
        '/actuator/health': {
          target: apiProxyTarget,
          changeOrigin: true,
          ws: false,
        },
      },
    },
  };
});
