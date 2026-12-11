#!/usr/bin/env python3
"""Guard the shipped Android brand across default and localized resources."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET


REPO_ROOT = Path(__file__).resolve().parents[2]
RESOURCE_ROOT = REPO_ROOT / "app" / "src" / "main" / "res"
DEFAULT_RESOURCE = RESOURCE_ROOT / "values" / "strings.xml"
EXPECTED_NAME = "Mylo"


def main() -> int:
    problems: list[str] = []
    if not DEFAULT_RESOURCE.is_file():
        print(f"Missing required default resource: {DEFAULT_RESOURCE}", file=sys.stderr)
        return 1

    definitions = 0
    default_has_app_name = False
    for resource_file in sorted(RESOURCE_ROOT.glob("values*/*.xml")):
        try:
            root = ET.parse(resource_file).getroot()
        except ET.ParseError as exc:
            problems.append(f"{resource_file.relative_to(REPO_ROOT)} is invalid XML: {exc}")
            continue

        labels = [item for item in root.findall("string") if item.get("name") == "app_name"]
        if not labels:
            continue
        if len(labels) != 1:
            problems.append(
                f"{resource_file.relative_to(REPO_ROOT)} defines app_name {len(labels)} times"
            )
            continue

        definitions += 1
        if resource_file == DEFAULT_RESOURCE:
            default_has_app_name = True

        actual_name = "".join(labels[0].itertext()).strip()
        if actual_name != EXPECTED_NAME:
            problems.append(
                f"{resource_file.relative_to(REPO_ROOT)}: app_name is {actual_name!r}; "
                f"expected {EXPECTED_NAME!r}"
            )

    if not default_has_app_name:
        problems.append("app/src/main/res/values/strings.xml must define the default app_name")
    if definitions == 0:
        problems.append("No production app_name resources were found")

    if problems:
        print("Production app-name regression detected:", file=sys.stderr)
        for problem in problems:
            print(f" - {problem}", file=sys.stderr)
        return 1

    print(f"Verified {definitions} production app_name resource(s): all are {EXPECTED_NAME!r}.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
