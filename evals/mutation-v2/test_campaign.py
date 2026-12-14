import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import campaign
from claude_driver import normalize
from scoring import Suite, read, save

TASK = {"id":"inv-1","domain":"inventory","split":"development"}
MUTANTS = [{"id":"m1"}]
SUITE = SimpleNamespace(by_task={"inv-1":MUTANTS})


class CheckpointTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.state = Path(self.temp.name)
        self.item = (TASK,1,"A")
        self.cell = campaign.cell_path(self.state,*self.item)

    def result(self, directory, valid=True):
        save(directory/"runs.json",{"runs":[dict(taskId="inv-1",run=1,attempt=1,valid=valid,
             passed=valid,exitReason="completed" if valid else "error",
             error="" if valid else "OpenCode HTTP 429 GoUsageLimitError resets in 6h 2m")]})

    def run_cell(self):
        return campaign.execute_cell(self.item,self.state,SUITE,None,None,None,{})

    def test_completed_sample_does_not_reissue_model_request(self):
        with patch.object(campaign,"call_agent",side_effect=lambda d,*_:self.result(d)) as agent, \
             patch.object(campaign,"score",return_value=(1,{"m1":{"state":"detected"}})):
            first,_=self.run_cell()
            second,_=self.run_cell()
            self.assertEqual(first,second)
            agent.assert_called_once()

    def test_existing_model_output_can_be_rescored_without_calling_model(self):
        attempt=self.cell/"attempt-0001"
        self.result(attempt)
        with patch.object(campaign,"call_agent") as agent, \
             patch.object(campaign,"score",return_value=(1,{"m1":{"state":"detected"}})):
            self.run_cell()
            agent.assert_not_called()

    def test_interrupted_call_is_not_replayed(self):
        save(self.cell/"attempt-0001/started.json",{"at":"previous"})
        with patch.object(campaign,"call_agent") as agent:
            value,_=self.run_cell()
            self.assertEqual(value["mutants"]["m1"]["state"],"unscored")
            agent.assert_not_called()

    def test_quota_rejection_preserved_when_resuming_after_explicit_resume(self):
        with patch.object(campaign,"call_agent",side_effect=lambda d,*_:self.result(d,False)):
            value,limit=self.run_cell()
        self.assertIsNone(value)
        self.assertEqual(limit["http_status"],"429")
        self.assertEqual(limit["reset_in"],"6h 2m")
        self.assertTrue((self.cell/"attempt-0001/provider-block.json").is_file())
        with patch.object(campaign,"call_agent",side_effect=lambda d,*_:self.result(d)) as agent, \
             patch.object(campaign,"score",return_value=(1,{"m1":{"state":"detected"}})):
            value,_=self.run_cell()
            agent.assert_called_once()
        self.assertTrue((self.cell/"attempt-0002/runs.json").is_file())
        self.assertEqual(read(self.cell/"attempt-0001/runs.json")["runs"][0]["valid"],False)
        self.assertEqual(value["tests"],1)

    def test_frozen_plan_is_balanced_and_separates_holdout(self):
        suite=Suite(campaign.ROOT/"evals/mutation-v2/suite.json")
        plan=list(campaign.build_plan(suite,3))
        self.assertEqual(len(plan),144)
        self.assertEqual(sum(arm=="B" for _,_,arm in plan),72)
        self.assertTrue(all(t["split"]=="development" for t,_,_ in plan[:96]))
        self.assertTrue(all(t["split"]=="holdout" for t,_,_ in plan[96:]))


class ClaudeResultTest(unittest.TestCase):
    def test_cache_tokens_count_and_only_candidate_is_allowed(self):
        expected="src/test/java/bench/ExampleCandidateTest.java"
        payload={"subtype":"success","is_error":False,"num_turns":4,
                 "modelUsage":{"glm-5.3":{}},
                 "usage":{"input_tokens":10,"cache_creation_input_tokens":6,
                          "cache_read_input_tokens":21,"output_tokens":8}}
        row=normalize(payload,0,"glm-5.3",{expected},expected,2.5,"example",1)
        self.assertTrue(row["passed"])
        self.assertEqual(row["inputTokens"],37)
        self.assertEqual(row["outputTokens"],8)
        self.assertEqual(row["requests"],4)
        self.assertFalse(normalize(payload,0,"glm-5.3",{expected,"pom.xml"},expected,2.5,
                                   "example",1)["passed"])
        self.assertEqual(normalize(payload,0,"different",{expected},expected,2.5,"example",1)
                         ["exitReason"],"unexpected_model")


if __name__=="__main__":
    unittest.main()
