import type { Metadata } from "next";
import "./globals.css";
export const metadata: Metadata = {
  title: "Mayis · Compra y recoge en tienda",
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
    <html lang="es" data-scroll-behavior="smooth">
      <body>{children}</body>
    </html>
  );
}
