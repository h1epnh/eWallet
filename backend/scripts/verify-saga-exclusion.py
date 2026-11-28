#!/usr/bin/env python3
"""Issue #137 / ADR-07 live check against a real wallet-service + Postgres (via Ingress).
Usage: verify-saga-exclusion.py [BASE_URL] [N]   (default https://api.ewallet-lab.local, 40)
1. N roots: :credit (recipient wallet) and :compensate (sender wallet) fired in parallel, released by a barrier.
   Invariant: per root exactly ONE row exists; the loser got 409 + X-Ledger-Refusal: SAGA_SIBLING_APPLIED.
2. by-key contract: own key 200, other user's key 404, unknown 404.
3. sequential both directions, key without saga fields keeps old behaviour.
"""
import json, ssl, sys, threading, time, urllib.request, urllib.error, uuid

BASE = sys.argv[1] if len(sys.argv) > 1 else "https://api.ewallet-lab.local"
N = int(sys.argv[2]) if len(sys.argv) > 2 else 40
CTX = ssl.create_default_context(); CTX.check_hostname = False; CTX.verify_mode = ssl.CERT_NONE


def call(method, path, body=None):
    req = urllib.request.Request(BASE + path, method=method, data=json.dumps(body).encode() if body else None,
                                 headers={"Content-Type": "application/json"})
    for attempt in range(6):  # the local TLS tunnel occasionally resets; every call here is idempotent by key
        try:
            with urllib.request.urlopen(req, context=CTX, timeout=30) as r:
                return r.status, dict(r.headers), r.read().decode()
        except urllib.error.HTTPError as e:
            return e.code, dict(e.headers), e.read().decode()
        except (urllib.error.URLError, ConnectionError, TimeoutError):
            time.sleep(1 + attempt)
    raise RuntimeError("unreachable: " + path)


def user():
    phone = "09" + str(int(time.time() * 1000))[-8:] + str(uuid.uuid4().int % 10)
    s, _, b = call("POST", "/users/register", {"phone": phone[:10], "name": "saga"})
    assert s == 201, (s, b)
    return json.loads(b)["id"]


def credit(uid, key, role, root):
    return call("POST", f"/wallets/{uid}/credit", {"amount": 1000, "type": "TRANSFER_IN", "reference": "t", "note": "saga",
                                                    "idempotencyKey": key, "sagaRootKey": root, "sagaRole": role})


def has(uid, key):
    return call("GET", f"/wallets/{uid}/transactions/by-key/{key}")[0] == 200


sender, recipient = user(), user()
bad = 0
for i in range(N):
    root = "saga-" + uuid.uuid4().hex
    barrier = threading.Barrier(2)
    res = {}

    def run(name, uid, key, role):
        barrier.wait()
        res[name] = credit(uid, key, role, root)

    ts = [threading.Thread(target=run, args=("credit", recipient, root + ":credit", "CREDIT")),
          threading.Thread(target=run, args=("comp", sender, root + ":compensate", "COMPENSATE"))]
    [t.start() for t in ts]; [t.join() for t in ts]
    c, k = has(recipient, root + ":credit"), has(sender, root + ":compensate")
    statuses = (res["credit"][0], res["comp"][0])
    loser_ok = all(r[0] == 200 or (r[0] == 409 and r[1].get("X-Ledger-Refusal") == "SAGA_SIBLING_APPLIED")
                   for r in res.values())
    if c == k or not loser_ok or sorted(statuses)[0] not in (200,) :
        # c==k: both rows or none = violation (or both refused/timed out)
        print("VIOLATION", root, "credit_row", c, "comp_row", k, statuses); bad += 1
print(f"parallel roots={N} violations={bad}")

# by-key contract
root = "saga-" + uuid.uuid4().hex
assert credit(recipient, root + ":credit", "CREDIT", root)[0] == 200
print("by-key own:", call("GET", f"/wallets/{recipient}/transactions/by-key/{root}:credit")[0])
print("by-key other user's key:", call("GET", f"/wallets/{sender}/transactions/by-key/{root}:credit")[0])
print("by-key unknown:", call("GET", f"/wallets/{recipient}/transactions/by-key/nope-{root}")[0])
s, h, b = credit(sender, root + ":compensate", "COMPENSATE", root)
print("compensate after credit:", s, h.get("X-Ledger-Refusal"))
s, h, b = credit(recipient, root + ":credit", "CREDIT", root)
print("replay own credit (idempotent):", s)
root2 = "saga-" + uuid.uuid4().hex
assert credit(sender, root2 + ":compensate", "COMPENSATE", root2)[0] == 200
s, h, b = credit(recipient, root2 + ":credit", "CREDIT", root2)
print("credit after compensate:", s, h.get("X-Ledger-Refusal"))
s, _, _ = call("POST", f"/wallets/{recipient}/credit", {"amount": 1000, "type": "TRANSFER_IN", "idempotencyKey": "plain-" + uuid.uuid4().hex + ":credit"})
print("no saga fields, key ends with :credit (old behaviour):", s)
print("mismatched key:", credit(recipient, "other:credit", "CREDIT", root)[0])
sys.exit(1 if bad else 0)
