import { Checkout } from "@/components/checkout";
export default async function Page({
  params,
}: {
  params: Promise<{ storeId: string }>;
}) {
  const { storeId } = await params;
  return <Checkout key={storeId} storeId={storeId} />;
}
