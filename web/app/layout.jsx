import AccessGate from "@/components/workspace";
import { BrandMark, SideNav, TopBar } from "@/components/shell";
import { cookies } from "next/headers";
import Link from "next/link";
import "./globals.css";

export const metadata = {
  title: "I2C console",
  description: "Receivables and payables agents: receipts, invoices, payment runs and templates per tenant",
};

export default async function RootLayout({ children }) {
  const saved = (await cookies()).get("i2c-theme")?.value;
  const theme = saved === "white" ? "white" : "matte"; // matte (dark navy) is the default
  return (
    <html lang="en" data-theme={theme} suppressHydrationWarning>
      <body>
        <div className="shell">
          <aside className="side">
            <Link href="/" className="brand"><BrandMark />I2C <span>console</span></Link>
            <SideNav />
          </aside>
          <TopBar theme={theme} />
          <main><AccessGate>{children}</AccessGate></main>
        </div>
      </body>
    </html>
  );
}
