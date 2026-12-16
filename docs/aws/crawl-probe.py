"""photochem crawl probe: can listing sources be reached from this network?

Runs as a Lambda handler or locally (python3 probe.py). Uses only the stdlib, and sends the
same requests and headers as the photochem crawler (sources/realtor.clj, sources/redfin.clj).
"""
import json
import time
import urllib.error
import urllib.request

UA = ("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")

RDC_HEADERS = {
    "Content-Type": "application/json", "Accept": "*/*", "Accept-Language": "en-US,en;q=0.9",
    "Origin": "https://www.realtor.com", "Referer": "https://www.realtor.com/",
    "rdc-client-name": "RDC_WEB_SRP_FS_PAGE", "rdc-client-version": "3.0.2515",
    "x-is-bot": "false", "User-Agent": UA,
}
GQL = "https://www.realtor.com/frontdoor/graphql"

FULL_QUERY = (
    "query GetHomeSearch($search_location: SearchLocation, $offset: Int) { "
    "homeSearch: home_search(query: { search_location: $search_location status: for_sale } "
    "bucket: { sort: \"fractal_v1.1.3_fr\" } limit: 50 offset: $offset) { "
    "count total results { property_id list_price last_update_date "
    "photos(https: true) { href tags { label } } } } }")

# ids-only inventory query (iteration 2 lead): no photos, no description
INVENTORY_QUERY = (
    "query Inv($search_location: SearchLocation, $offset: Int) { "
    "homeSearch: home_search(query: { search_location: $search_location status: for_sale } "
    "limit: 200 offset: $offset) { count total results { property_id status list_price "
    "last_update_date } } }")

# sorted by last_update_date (iteration 2 lead: incremental watermark)
SORTED_QUERY = (
    "query Sorted($search_location: SearchLocation) { "
    "homeSearch: home_search(query: { search_location: $search_location status: for_sale } "
    "sort: [{ field: last_update_date, direction: desc }] limit: 5) { total results { "
    "property_id last_update_date } } }")


def fetch(url, data=None, headers=None, max_bytes=2_000_000):
    t0 = time.time()
    req = urllib.request.Request(url, data=data, headers=headers or {"User-Agent": UA})
    try:
        with urllib.request.urlopen(req, timeout=25) as r:
            body = r.read(max_bytes)
            return {"status": r.status, "bytes": len(body), "ms": int((time.time() - t0) * 1000),
                    "ctype": r.headers.get("Content-Type"), "_body": body}
    except urllib.error.HTTPError as e:
        body = e.read(4000)
        return {"status": e.code, "bytes": len(body), "ms": int((time.time() - t0) * 1000),
                "ctype": e.headers.get("Content-Type"), "_body": body}
    except Exception as e:  # network-level failure
        return {"status": -1, "error": repr(e), "ms": int((time.time() - t0) * 1000), "_body": b""}


def markers(body):
    b = body[:20000].decode("utf-8", "replace").lower()
    return [m for m in ("captcha", "perimeterx", "px-captcha", "access denied", "cloudflare",
                        "akamai", "blocked", "robot") if m in b]


def gql(query, variables, op):
    payload = json.dumps({"operationName": op, "query": query, "variables": variables}).encode()
    r = fetch(GQL, payload, RDC_HEADERS)
    out = {k: v for k, v in r.items() if k != "_body"}
    out["markers"] = markers(r["_body"])
    try:
        d = json.loads(r["_body"])
        out["gql_errors"] = [e.get("message") for e in d.get("errors") or []][:2]
        hs = (d.get("data") or {}).get("homeSearch") or {}
        res = hs.get("results") or []
        out["total"] = hs.get("total")
        out["results"] = len(res)
        out["_results"] = res
    except Exception:
        out["parse"] = "not json"
        out["snippet"] = r["_body"][:200].decode("utf-8", "replace")
    return out


def probe():
    out = {}
    loc = {"location": "Parker, CO"}
    full = gql(FULL_QUERY, {"search_location": loc, "offset": 0}, "GetHomeSearch")
    photo_url = None
    for res in full.pop("_results", []) or []:
        for ph in res.get("photos") or []:
            if ph.get("href"):
                photo_url = ph["href"].replace("s.jpg", "rd-w1280_h960.jpg")
                break
        if photo_url:
            break
    out["realtor_search"] = full
    time.sleep(2)
    inv = gql(INVENTORY_QUERY, {"search_location": loc, "offset": 0}, "Inv")
    inv.pop("_results", None)
    out["realtor_inventory_ids_only"] = inv
    time.sleep(2)
    srt = gql(SORTED_QUERY, {"search_location": loc}, "Sorted")
    rs = srt.pop("_results", None) or []
    srt["first_dates"] = [x.get("last_update_date") for x in rs]
    out["realtor_sorted_by_update"] = srt
    if photo_url:
        r = fetch(photo_url)
        out["realtor_photo"] = {k: v for k, v in r.items() if k != "_body"}
    # Redfin gis around Parker (same params as sources/redfin.clj fetch-bbox)
    w, s, e, n = -104.85, 39.45, -104.67, 39.59
    poly = f"{w} {s},{e} {s},{e} {n},{w} {n},{w} {s}"
    q = urllib.parse.urlencode({"al": 1, "num_homes": 350, "poly": poly, "status": 9,
                                "uipt": "1,2,3", "v": 8, "ord": "redfin-recommended-asc"})
    r = fetch("https://www.redfin.com/stingray/api/gis?" + q,
              headers={"User-Agent": UA, "Accept": "application/json"})
    rf = {k: v for k, v in r.items() if k != "_body"}
    rf["markers"] = markers(r["_body"])
    body = r["_body"].decode("utf-8", "replace")
    try:
        d = json.loads(body[4:] if body.startswith("{}&&") else body)
        homes = (d.get("payload") or {}).get("homes") or []
        rf["resultCode"] = d.get("resultCode")
        rf["homes"] = len(homes)
        h = homes[0] if homes else None
        if h:
            mls = str((h.get("mlsId") or {}).get("value", ""))
            photo = f"https://ssl.cdn-redfin.com/photo/{h.get('dataSourceId')}/bigphoto/{mls[-3:]}/{mls}_0.jpg"
            pr = fetch(photo)
            out["redfin_photo"] = {k: v for k, v in pr.items() if k != "_body"}
    except Exception:
        rf["parse"] = "not json"
        rf["snippet"] = body[:200]
    out["redfin_gis"] = rf
    try:
        out["egress_ip"] = fetch("https://checkip.amazonaws.com")["_body"].decode().strip()
    except Exception:
        pass
    return out


import urllib.parse  # noqa: E402


def handler(event, context):
    return probe()


if __name__ == "__main__":
    print(json.dumps(probe(), indent=1))
