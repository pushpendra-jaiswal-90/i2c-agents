import Link from "next/link";
import "./globals.css";

export const metadata = {
  title: "I2C console",
  description: "Receivables and payables agents: receipts, invoices, payment runs and templates per tenant",
};

export default function RootLayout({ children }) {
  return (
    <html lang="en">
      <body>
        <header className="top">
          <Link href="/" className="brand">
            I2C <span>console</span>
          </Link>
          <span className="top-note">Agents post through the MCP gateway. Large amounts and every payment run wait for a named approver.</span>
          <Link href="/admin" className="top-link">Admin</Link>
        </header>
        <main>{children}</main>
      </body>
    </html>
  );
}
