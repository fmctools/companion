# slots-vectors.json: how many app slots the watch has for each model and stub, from the SDK's own install.slots
# (cmf-watch-sdk src/wp2apps/install.py). Both apps' tests read it (WireKit appSlots, Android wire appSlots), so a
# stub that changes the count fails both until the apps follow.
#   $CMF_SDK/.venv/bin/python -B tools/slots-vectors.py > ios/WireKit/Tests/WireKitTests/slots-vectors.json
# CMF_SDK: a cmf-watch-sdk checkout (default ~/Developer/pet/cmf-watch-sdk); run it with the SDK's venv.
import json, os, sys

sys.path.insert(0, os.path.join(os.path.expanduser(os.environ.get("CMF_SDK", "~/Developer/pet/cmf-watch-sdk")), "src"))
from wp2apps import install as i  # noqa: E402

cases = [{"model": m, "stub": v, "slots": i.slots(i.Stub(v, None, m))}
         for m in (i.MODEL_WP2, i.MODEL_WP3) for v in range(1, 81)]
print(json.dumps({"cases": cases}, indent=1))
