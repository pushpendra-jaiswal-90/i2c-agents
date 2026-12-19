import ModuleHome from "@/components/module-home";

export default async function Overview({searchParams}) {
  return <ModuleHome source={(await searchParams).view} ap />;
}
