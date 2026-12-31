"use client";

import { Offers } from "@/components/subscriptions";
import Link from "next/link";
import { useParams, usePathname } from "next/navigation";
import { I2C } from "@/lib/api";
import { useWorkspace } from "@/components/workspace";
import { useLoad } from "@/components/ui";

// The first route in each workflow is its landing page. Keep every deep link addressable.
const arGroups = [
  [["", "Overview"], ["/attention", "Needs attention"]],
  [["/invoices", "Invoices"], ["/quality", "Invoice quality"], ["/templates", "Templates"]],
  [["/collections", "Collections"], ["/requests", "Payment requests"], ["/replies", "Replies"], ["/collection-routes","Collection routes"]],
  [["/receipts", "Receipts"], ["/payments", "Detected payments"], ["/bank", "Bank files"], ["/exceptions", "Cash exceptions"], ["/deductions", "Deductions"]],
  [["/customers", "Customers"], ["/orders", "Orders"], ["/credit", "Credit"], ["/memory", "Customer memory"]],
  [["/forecast", "Forecast"]], [["/market", "AR marketplace"]],
];
const apGroups = [
  [["/ap", "Overview"]], [["/ap/attention", "Needs attention"]],
  [["/payables", "Bills and payment runs"], ["/ap/bank", "Bank files"], ["/ap/templates","Payment advice"]],
  [["/routes", "Vendor routes"]], [["/ap/market", "AP financing"]],
];
const receivables = arGroups.flat();
const payables = apGroups.flat();
const settings = [["/controls", "Controls"], ["/bookkeeping", "Bookkeeping"], ["/integrations", "Integrations"], ["/people", "People"]];

export default function TenantLayout({ children }) {
  const {tenant}=useParams();
  return <Company key={tenant} tenant={tenant}>{children}</Company>;
}

function Company({tenant,children}) {
  const {role,has,modules:paid=[]}=useWorkspace();
  const arPaid=paid.includes("ar");
  const apPaid=paid.includes("ap") && !["partner","accounts_executive"].includes(role);
  const base="/t/"+tenant;
  const section=usePathname().slice(base.length);
  const company=useLoad(()=>I2C.tenants().then(ts=>ts.find(t=>t.id===tenant)),[tenant]);
  const practice=section==="/practice" || (company.data?.product==="practice" && has("practice.work"));
  const ar=practice ? [["/practice","Fees and collections"]] : receivables;
  const matches=([path])=>section===path || (path && path!=="/ap" && section.startsWith(path+"/"));
  const workspace=settings.filter(([path])=>(path!=="/integrations" || arPaid) && (path!=="/bookkeeping" || arPaid || apPaid));
  const active=settings.some(matches) ? workspace : payables.some(matches) ? payables : ar;
  const locked=active===payables ? !apPaid : active===ar || section==="/integrations" ? !arPaid : false;
  const groups=active===payables ? apGroups : active===receivables ? arGroups : active.map(tab=>[tab]);
  const current=groups.find(group=>group.some(matches));
  const modules=[[ar,"Receivables (AR)"],[payables,"Payables (AP)"],[workspace,"Workspace"]];
  return <>
    <nav className="module-tabs" aria-label="Company modules">

      {modules.map(([tabs,label])=> {
        if((tabs===payables && !apPaid) || (tabs===ar && !arPaid)) return null;
        return <Link key={label} className="tab" aria-current={active===tabs?"location":undefined} href={base+tabs[0][0]}>{label}</Link>;
      })}
    </nav>
    <nav className="tabs" aria-label="Sections">
      <span className="tenant-chip">{company.data?.name || tenant}</span>
      {!locked && groups.map(group=><Link key={group[0][0]} className={current===group?"tab active":"tab"}
        aria-current={current===group?"location":undefined} href={base+group[0][0]}>{group[0][1]}</Link>)}
    </nav>
    {!locked && current?.length>1 && section!=="" && <nav className="workflow-links" aria-label="Related tasks">
      {current.map(tab=><Link key={tab[0]} aria-current={matches(tab)?"page":undefined} href={base+tab[0]}>{tab[1]}</Link>)}
    </nav>}
    {locked ? <div className="page"><h1>Module unavailable</h1>
      <Offers only={active===payables?"ap":"ar"}/><Link href="/">Back to companies</Link></div> : children}
  </>;
}
