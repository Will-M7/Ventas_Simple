import type { Metadata } from "next";
import "./globals.css";
export const metadata: Metadata = {
  title: "Cerca · Tu tienda, más cerca",
  description:
    "Elige tu sucursal, compra tus favoritos y sigue tu pedido para recoger en tienda.",
  robots: { index: false, follow: false },
};
export default function RootLayout({
  children,
}: {
  children: React.ReactNode;
}) {
  return (
    <html lang="es">
      <body>{children}</body>
    </html>
  );
}
