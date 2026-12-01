"""Validate a staged city assembly's exact parts, plot envelope, and material budget."""
import argparse
import collections
import itertools
import json
import math
from pathlib import Path

from index_city_assets import CATALOG, ROOT, load, save, sha


def transformed_corners(row, placement):
    lo, hi = row["bounds"]
    if row["axis_units"].startswith("glTF"):
        lo, hi = [lo[0], -hi[2], lo[1]], [hi[0], -lo[2], hi[1]]
    yaw = math.radians(placement["yaw_z_degrees"])
    tx, ty, tz = placement["origin_z_up_m"]
    c, s = math.cos(yaw), math.sin(yaw)
    for x, y, z in itertools.product(*zip(lo, hi)):
        yield tx + c*x - s*y, ty + s*x + c*y, tz + z


def check(plan, catalog, inventory):
    plots = load(ROOT / "data/construction-plots.json")["allowed_sizes"]
    plot = next(row["bounds_z_up"] for row in plots if row["id"] == plan["plot_id"])
    lookup = {(row["id"], row["sha256"]): row for row in catalog["assets"]}
    budget = collections.Counter()
    included = []
    unresolved = []
    errors = []
    ids = set()
    for pose in plan["placements"]:
        ident = pose["id"]
        if ident in ids:
            errors.append(f"{ident}: placement ID reused")
        ids.add(ident)
        row = lookup.get((pose["component_id"], pose["sha256"]))
        if row is None:
            errors.append(f"{ident}: asset/version missing from city catalog")
            continue
        path = (ROOT / pose["path"]).resolve()
        if not path.is_relative_to(ROOT) or not path.is_file() or sha(path.read_bytes()) != row["sha256"]:
            errors.append(f"{ident}: actual staged file differs from recipe")
            continue
        if pose["scale"] != 1 or not all(math.isfinite(x) for x in pose["origin_z_up_m"]):
            errors.append(f"{ident}: invalid unscaled transform")
            continue
        if row.get("build_scope") == "editor staging" and row.get("rotation") != "free yaw":
            if pose["yaw_z_degrees"] % 90 != 0:
                errors.append(f"{ident}: city module requires a quarter turn")
        for coord in transformed_corners(row, pose):
            if any(value < lo - .0001 or value > hi + .0001
                   for value, lo, hi in zip(coord, *plot)):
                errors.append(f"{ident}: transformed bounds leave {plan['plot_id']}")
                break
        profile = catalog["profiles"].get(row.get("profile"))
        costs = profile["proposed_build_cost"] if profile else {}
        if costs:
            budget.update(costs)
            included.append(ident)
        else:
            unresolved.append(ident)

    return {"assembly": plan["id"], "plot": plan["plot_id"], "parts_checked": len(ids),
            "errors": errors, "quoted_components": included,
            "components_without_build_cost": unresolved, "proposed_material_budget": dict(budget),
            "inventory_shortfall": None if inventory is None else {
                item: amount - inventory.get(item, 0) for item, amount in budget.items()
                if amount > inventory.get(item, 0)
            },
            "scope": "Editor planning. Material budgets are proposals. Reimported geometry provides clearance evidence."}


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("assembly", type=Path)
    cli.add_argument("--inventory", type=Path, help="Optional JSON map of item ID to available quantity")
    cli.add_argument("--report", type=Path)
    args = cli.parse_args()
    inv = load(args.inventory) if args.inventory else None
    if inv is not None and (not isinstance(inv, dict) or
                             any(type(n) is not int or n < 0 for n in inv.values())):
        cli.error("inventory counts must be non-negative integers")
    result = check(load(args.assembly), load(CATALOG), inv)
    if args.report:
        save(args.report, result)
    print(json.dumps(result, indent=2))
    return 1 if result["errors"] or result["inventory_shortfall"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
