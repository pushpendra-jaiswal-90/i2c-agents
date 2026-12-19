import hashlib
import json
import unittest
from datetime import date
import duckdb
from shadow import DEST, OUT, ROOT, evidence, engine, lower


class ShadowTests(unittest.TestCase):
    def test_ambiguous_and_conflicting(self):
        d=date.today()
        rates={(d,"USD","USD"):1000000,(d,"INR","USD"):12000}
        items={"A":("USD",500),"B":("USD",500),"C":("INR",10000)}
        for note,amount,reason in [(None,500,"ambiguous amount"),("UNKNOWN-A",500,"invalid reference"),
                                   ("C",50,"ambiguous FX"),("A",-500,"reversal"),("A",501,"amount conflict")]:
            self.assertEqual(evidence(note,amount,"USD",d,"party",items,rates),(None,reason))

    def test_fx_partial(self):
        d=date.today()
        req,reason=evidence("INV-123",4200,"INR",d,"p",{"INV-123":("USD",100)}, {(d,"USD","INR"):84000000})
        self.assertEqual(reason,"FX reference")
        row=engine("match",[req])[0]
        self.assertEqual(row["apps"],[["INV-123",50]])
        self.assertEqual(row["deductions"],0)
        self.assertEqual(row["held"],0)

    def test_artifacts(self):
        report=json.loads((DEST/"summary.json").read_text())
        self.assertEqual(report["snapshot"],hashlib.sha256((ROOT.parent/"web/lib/demo-fx.json").read_bytes()).hexdigest())
        self.assertEqual(report["mode"],"shadow")
        self.assertEqual(len(report["firms"]),5)
        for tenant,firm in report["firms"].items():
            with duckdb.connect(str(OUT/tenant/"finance.duckdb"),read_only=True) as db:
                for side in ("AR","AP"):
                    path=str(DEST/tenant/(side+"-matches.parquet"))
                    totals=db.execute("""SELECT count(*),count(distinct payment_id), count(proposed_invoice), count(*) FILTER(WHERE correct),
                            count(*) FILTER(WHERE proposed_invoice IS NOT NULL AND NOT correct AND evidence<>'amount only'),
                            count(*) FILTER(WHERE decision NOT IN ('review','shadow') OR (actual_minor<0 AND decision<>'review'))
                            FROM read_parquet(?) WHERE tenant=? AND side=?""",[path,tenant,side]).fetchone()
                    m=firm[side]["matches"]
                    n=db.execute("SELECT count(*) FROM payments WHERE side=?",[side]).fetchone()[0]
                    self.assertEqual(totals,(n,n,m["proposed"],m["correct"],0,0))
                    self.assertEqual(m["total"]+m["reversals"],n)
                    self.assertEqual(m["lower95"],lower(m["correct"],m["proposed"]))
                    for period in ["forecast","backtest"]:
                        f=firm[side][period]
                        self.assertEqual(len(f["expected"]),13)
                        self.assertEqual(len(f["benchmark"]),13)
                        if period=="backtest":
                            for k,v in [("expected","wape"),("benchmark","benchmarkWape")]:
                                self.assertAlmostEqual(f[v],sum(abs(a-b) for a,b in zip(f[k],f["actual"]))/sum(map(abs,f["actual"])))
                self.assertEqual(firm["liquidity"]["benchmark"],[a-b for a,b in zip(firm["AR"]["forecast"]["benchmark"],firm["AP"]["forecast"]["benchmark"])])


if __name__=="__main__":
    unittest.main()
