import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

// Das Ergebnis landet direkt in der Android-App. Das Handy liefert es auch an den Browser am PC aus.
export default defineConfig({
  plugins: [react()],
  build: { outDir: "../android/app/src/main/assets/www", emptyOutDir: true, assetsInlineLimit: 0 },
});
