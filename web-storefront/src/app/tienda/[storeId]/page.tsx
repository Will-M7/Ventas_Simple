import { Catalog } from "@/components/catalog";
export default async function Page({
  params,
}: {
  params: Promise<{ storeId: string }>;
}) {
  const { storeId } = await params;
  return <Catalog key={storeId} storeId={storeId} />;
}
