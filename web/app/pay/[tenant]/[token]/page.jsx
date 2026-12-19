"use client";

import { Suspense } from "react";
import { useParams, useSearchParams } from "next/navigation";
import { I2C } from "@/lib/api";
import { ErrorNote, Loading, Money, useLoad } from "@/components/ui";
import { PayModes } from "@/components/paymodes";

/** The page a customer opens from a payment request. It shows only who to pay, how much, and how. */
export default function PayPagePage() {
  return <Suspense fallback={<Loading />}><PayPage /></Suspense>;
}

function PayPage() {
  const { tenant, token } = useParams();
  const search = useSearchParams();
  const data = useLoad(() => I2C.payPage(tenant, token), [tenant, token]);
  const d = data.data;
  const processor = search.get("processor");
  return (
    <div className="page pay">
      <ErrorNote error={data.error} />
      {!d ? <Loading /> : (
        <>
          <h1>Pay {d.payee}</h1>
          <p>Invoice <span className="mono">{d.invoiceId}</span> · <strong><Money cents={d.dueCents} currency={d.currency} /></strong> due
            {d.dueCents !== d.amountCents ? <> (of <Money cents={d.amountCents} currency={d.currency} />)</> : null}</p>
          <p className="muted small">Quote <span className="mono">{d.reference}</span> with any transfer so it is matched to your invoice. Link valid until {d.expiresAt}.</p>
          {processor ? (
            <div className="note warn">
              Card and local-transfer checkout opens the processor's own page ({processor}). This installation is not connected to {processor}'s live
              API yet, so no checkout is shown here: connect the processor's keys to create live checkout links.
            </div>
          ) : null}
          {d.status === "paid" ? <div className="note good">This invoice is paid. Thank you.</div> :
           d.status === "compliance_review" ? <div className="note warn">This request is being checked. You will get the payment details shortly.</div> :
           ["expired", "cancelled", "refunded"].includes(d.status) ? <div className="note bad">This payment link is {I2C.statusLabel(d.status).toLowerCase()}. Ask {d.payee} for a new one.</div> :
           <PayModes modes={d.modes} />}
        </>
      )}
    </div>
  );
}
