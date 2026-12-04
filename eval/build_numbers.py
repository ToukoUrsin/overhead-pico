"""Merges measured results into numbers.json and copies it to the backend and the app assets.
Inputs: android/out/sgp4-report.json (from the unit test) and eval/results.json (agent eval)."""
import json, os, shutil
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
p = lambda *a: os.path.join(ROOT, *a)
nums = json.load(open(p("numbers.json"))) if os.path.exists(p("numbers.json")) else {}
if os.path.exists(p("android", "out", "sgp4-report.json")):
    s = json.load(open(p("android", "out", "sgp4-report.json")))
    nums["sgp4_max_position_error_km"] = s["vallado"]["max_pos_err_km"] if "vallado" in s and s["vallado"]["max_pos_err_km"] > s.get("active", {}).get("max_pos_err_km", 0) else s.get("max_pos_err_km", nums.get("sgp4_max_position_error_km"))
    nums["sgp4_report"] = s
r = json.load(open(p("eval", "results.json")))
nums.update({
    "agent_pass_median_error_s": round(r["tools"]["median_error_s"], 2),
    "agent_pass_max_error_s": round(r["tools"]["max_error_s"], 2),
    "pass_questions": r["tools"]["asked"],
    "agent_answered": r["tools"]["answered"],
    "baseline_answered": r["no_tools"]["answered"],
    "baseline_errors_days": [round(x["no_tools"]["error_s"] / 86400, 1) for x in r["rows"] if x["no_tools"]["error_s"] is not None],
    "eval_model": r["model"], "eval_catalog": r["catalog"],
    "note": "Pass eval: " + str(r["tools"]["asked"]) + " questions (ISS, Tianhe, Hubble over Helsinki, Tokyo, New York, Sydney), ground truth Skyfield on the same CelesTrak elements. Without tools the model gave a time in " + str(r["no_tools"]["answered"]) + " of " + str(r["no_tools"]["asked"]) + " cases.",
})
json.dump(nums, open(p("numbers.json"), "w"), indent=1)
shutil.copy(p("numbers.json"), p("backend", "numbers.json"))
shutil.copy(p("numbers.json"), p("android", "app", "src", "main", "assets", "verified.json"))
print(json.dumps({k: v for k, v in nums.items() if k != "sgp4_report"}, indent=1))
