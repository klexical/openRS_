import unittest
import review_evidence as e

patch = b"diff --git a/foo b/foo\n"
scope = dict(repository="klexical/openRS_", pr=1, base="main", base_sha="a"*40,
             sha="b"*40, diff_sha256=e.digest(patch))
owner = dict(scope, authors=["test:writer"])
a = dict(scope=scope, seat="A", session="test:first", provider="fixture", model="sample",
         independent=True, verdict="clear", report="Synthetic first report with observations about the reviewed patch, risks and test coverage.")
b = dict(a, seat="B", session="test:second", report="Synthetic independent report covering assumptions, regressions and gaps in test evidence.")

class Evidence(unittest.TestCase):
    def test_pair(self):
        result = e.check(owner, patch, [a,b])
        self.assertEqual(len(result),2)
        self.assertEqual(result[0],e.check(owner,patch,[b,a])[1])
        self.assertNotIn("test:first",str(result))
        self.assertNotIn(a["report"],str(result))
        self.assertEqual(result[0]["candidate_inputs"]["report"],result[0]["evidence_sha256"][:32])

    def test_block(self):
        gap = dict(a,verdict="real-gap")
        self.assertEqual(e.check(owner,patch,[gap]), e.check(owner,patch,[gap,b]))
        self.assertEqual(len(e.check(owner,patch,[gap,dict(b,verdict="real-gap")])),2)

    def test_reject(self):
        for change in [dict(session="TEST:writer"),dict(session=a["session"]),dict(seat="A"),
                       dict(report="  "+a["report"].upper()),dict(report="ok"),dict(independent=False),
                       dict(independent="true"),dict(provider=""),dict(model="unknown"),dict(session="unknown"),dict(session="test:"),dict(verdict="unsure")]:
            with self.subTest(change=change), self.assertRaises(ValueError):
                e.check(owner,patch,[a,dict(b,**change)])
        for k in scope:
            with self.subTest(field=k), self.assertRaises(ValueError):
                e.check(owner,patch,[a,dict(b,scope=dict(scope,**{k:"wrong"}))])
        for s,p,records in [(owner,patch,[a]), (owner,patch+b"x",[a,b]), (dict(owner,authors=[]),patch,[a,b])]:
            with self.assertRaises(ValueError):
                e.check(s,p,records)
        with self.assertRaises(ValueError):
            e.unique([("seat","A"),("seat","B")])

if __name__ == "__main__":
    unittest.main()
