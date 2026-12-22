"use client";

import Image from "next/image";
import { useRef } from "react";
import { MapPin, ShoppingBag } from "lucide-react";
import { useParallax } from "./motion";

export function HeroArt() {
  const scene = useRef<HTMLDivElement>(null);
  useParallax(scene);
  return (
    <div className="hero-scene" ref={scene}>
      <div className="hero-object">
        <Image
          src="/images/mayis-hero-3d.webp"
          alt=""
          width={2048}
          height={2048}
          preload
          unoptimized
        />
      </div>
      <div className="glass-tag pickup">
        <MapPin size={19} />
        Recojo en tienda
      </div>
      <div className="glass-tag guest">
        <ShoppingBag size={18} />
        Compra sin cuenta
      </div>
    </div>
  );
}
