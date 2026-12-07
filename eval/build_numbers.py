"""Merges measured results into numbers.json and copies it to the backend and the app assets.
Inputs: android/out/sgp4-report.json (from the unit test) and eval/results.json (agent eval)."""
import json, os, shutil
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
p = lambda *a: os.path.join(ROOT, *a)
nums = json.load(open(p("numbers.json"))) if os.path.exists(p("numbers.json")) else {}
if os.path.exists(p("android", "out", "sgp4-report.json")):
    s = json.load(open(p("android", "out", "sgp4-report.json")))
    nums["sgp4_max_position_error_km"] = max(s[k]["max_position_error_km"] for k in ("active", "vallado") if k in s)
    nums["sgp4_points"], nums["sgp4_satellites"] = s["points_compared"], s["satellites"]
    nums["sgp4_report"] = s
if os.path.exists(p("android", "out", "passes-report.json")):
    pr = json.load(open(p("android", "out", "passes-report.json")))
    nums.update({"pass_finder_reference_passes": pr["reference_passes"], "pass_finder_matched": pr["matched"],
                 "pass_finder_missed_peaking_above_1_deg": pr["missed_peaking_above_1_deg"],
                 "pass_finder_satellites": pr["satellites"], "pass_finder_cities": pr["cities"], "pass_finder_days": pr["days"],
                 "pass_finder_rise_median_s": round(pr["rise_median_s"], 3), "pass_finder_rise_max_s": round(pr["rise_max_s"], 3),
                 "pass_finder_max_elevation_diff_deg": round(pr["max_elevation_max_diff_deg"], 3), "pass_finder_report": pr})
    if "sunlit_dark_sky_agree" in pr:
        nums.update({"pass_finder_sunlit_dark_sky_agree": pr["sunlit_dark_sky_agree"], "pass_finder_sunlit_but_too_faint": pr["sunlit_but_too_faint"]})
r = json.load(open(p("eval", "results.json")))
# Earlier baseline (no-tools) runs are kept and pooled, so a lucky or unlucky run is not cherry-picked.
prior = json.load(open(p("eval", "baseline_prior.json"))) if os.path.exists(p("eval", "baseline_prior.json")) else []
nums.update({
    "agent_pass_median_error_s": round(r["tools"]["median_error_s"], 2),
    "agent_pass_max_error_s": round(r["tools"]["max_error_s"], 2),
    "pass_questions": r["tools"]["asked"],
    "agent_answered": r["tools"]["answered"],
    "baseline_runs": prior + [{"run": len(prior) + 1, "results_commit": "this commit", "answered": r["no_tools"]["answered"], "asked": r["no_tools"]["asked"]}],
    "baseline_answered": sum(x["answered"] for x in prior) + r["no_tools"]["answered"],
    "baseline_asked": sum(x["asked"] for x in prior) + r["no_tools"]["asked"],
    "baseline_errors_days": [round(x["no_tools"]["error_s"] / 86400, 1) for x in r["rows"] if x["no_tools"]["error_s"] is not None],
    "agent_within_60_s": r["tools"]["within_60_s"],
    "guess_answered": r["guess"]["answered"], "guess_asked": r["guess"]["asked"],
    "guess_median_error_min": round(r["guess"]["median_error_s"] / 60) if r["guess"]["median_error_s"] is not None else None,
    "guess_within_5_min": r["guess"]["within_5_min"],
    "guess_errors_min": sorted(round(x["guess"]["error_s"] / 60) for x in r["rows"] if x["guess"]["error_s"] is not None),
    "eval_model": r["model"], "eval_catalog": r["catalog"],
    "note": "Pass eval: " + str(r["tools"]["asked"]) + " questions (ISS, Tianhe, Hubble over Helsinki, Tokyo, New York, Sydney), ground truth Skyfield on the same CelesTrak elements. Told to give its best estimate without tools, the same model's rise times were off by a median " + str(round(r["guess"]["median_error_s"] / 60)) + " min (" + str(r["guess"]["within_5_min"]) + " of " + str(r["guess"]["answered"]) + " within 5 min). Asked plainly without tools it gave a time in " + str(sum(x["answered"] for x in prior) + r["no_tools"]["answered"]) + " of " + str(sum(x["asked"] for x in prior) + r["no_tools"]["asked"]) + " tries over " + str(len(prior) + 1) + " runs.",
})
if os.path.exists(p("eval", "brightness_report.json")):
    b = json.load(open(p("eval", "brightness_report.json")))
    nums.update({"brightness_test_rows": b["test_rows"], "brightness_test_objects": b["test_objects"],
                 "brightness_mae_mag": b["model"]["mae"], "brightness_flat_mae_mag": b["flat"]["mae"],
                 "eye_accuracy_new": b["model"]["eye_accuracy"], "eye_accuracy_v1": b["v1"]["eye_accuracy"],
                 "eye_accuracy_flat": b["flat"]["eye_accuracy"], "eye_false_visible_new": b["model"]["eye_fp"],
                 "eye_false_visible_v1": b["v1"]["eye_fp"], "eye_missed_new": b["model"]["eye_fn"],
                 "brightness_measured_visible": b["measured_visible"],
                 "brightness_mae_unseen_mag": (b.get("model_unseen") or {}).get("mae"),
                 "eye_accuracy_unseen": (b.get("model_unseen") or {}).get("eye_accuracy"),
                 "payload_test_rows": (b.get("payloads_only") or {}).get("rows"),
                 "payload_test_objects": (b.get("payloads_only") or {}).get("objects"),
                 "payload_mae_mag": ((b.get("payloads_only") or {}).get("model") or {}).get("mae"),
                 "payload_flat_mae_mag": ((b.get("payloads_only") or {}).get("flat") or {}).get("mae"),
                 "payload_eye_accuracy_new": ((b.get("payloads_only") or {}).get("model") or {}).get("eye_accuracy"),
                 "payload_eye_accuracy_v1": (b.get("payloads_only") or {}).get("v1_eye_accuracy"),
                 "brightness_report": b})
json.dump(nums, open(p("numbers.json"), "w"), indent=1)
shutil.copy(p("numbers.json"), p("backend", "numbers.json"))
shutil.copy(p("numbers.json"), p("android", "app", "src", "main", "assets", "verified.json"))
print(json.dumps({k: v for k, v in nums.items() if not k.endswith("_report")}, indent=1))
