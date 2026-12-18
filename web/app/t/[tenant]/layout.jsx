"use client";

import Link from "next/link";
import { useParams, usePathname } from "next/navigation";

const tabs = [
  ["", "Overview"],
  ["/attention", "Needs attention"],
  ["/customers", "Customers"],
  ["/orders", "Orders"],
  ["/payments", "Detected payments"],
  ["/receipts", "Receipts"],
  ["/bank", "Bank files"],
  ["/invoices", "Invoices"],
  ["/payables", "Payables"],
  ["/templates", "Templates"],
];

export default function TenantLayout({ children }) {
  const { tenant } = useParams();
  const path = usePathname();
  const base = `/t/${tenant}`;
  return (
    <div>
      <nav className="tabs" aria-label="Sections">
        <span className="tenant-chip">{tenant}</span>
        {tabs.map(([href, label]) => {
          const target = base + href;
          const active = href === "" ? path === base : path.startsWith(target);
          return (
            <Link key={href} href={target} className={active ? "tab active" : "tab"} aria-current={active ? "page" : undefined}>
              {label}
            </Link>
          );
        })}
      </nav>
      {children}
    </div>
  );
}
