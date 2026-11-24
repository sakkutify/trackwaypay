import { defineConfig, loadEnv } from 'vite';
import react from '@vitejs/plugin-react';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', '');
  const proxy = { '/api': env.TRACKWAYPAY_DEV_API || 'http://127.0.0.1:8080' };
  return { plugins: [react()], server: { port: 5173, proxy }, preview: { port: 5173, proxy } };
});