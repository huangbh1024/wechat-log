#!/usr/bin/env python3
"""Collect a single named group and calendar day using an already configured wx-cli."""
import argparse
import datetime as dt
import json
import os
from pathlib import Path
import subprocess
import sys
from zoneinfo import ZoneInfo

def wx(*args):
    p = subprocess.run(["wx-cli", *args, "--no-server", "--format", "json"],
                       capture_output=True, text=True, timeout=180)
    if p.returncode:
        raise ValueError("wx-cli 查询失败。"+(p.stderr.strip().splitlines() or ["请检查 wx-cli status"])[-1])
    return json.loads(p.stdout)

def resolve(name):
    if name.endswith("@chatroom"):
        return name
    if not name.strip():
        raise ValueError("请指定群名")
    result = wx("contacts", "--search", name, "--all")
    if result.get("paging",{}).get("has_more"):
        raise ValueError("候选群过多，请指定确切群 ID")
    ids = {c["user_name"] for c in result["items"]
           if c.get("user_name","").endswith("@chatroom")
           and name in (c.get("nick_name"),c.get("remark"),c.get("display_name"))}
    if len(ids)!=1:
        raise ValueError(f"精确匹配 {len(ids)} 个群。请用 wx-cli contacts --search 核对群名或提供唯一的 @chatroom ID。")
    return ids.pop()

def collect(room, start, end):
    rows=[]
    total=None
    skipped=0
    seen=set()
    while True:
        page=wx("query",room,"--since",str(start),"--until",str(end-1),
                "--order","asc","--limit","2000","--offset",str(len(rows)))
        part=page["items"]
        info=page["paging"]
        target=info.get("total")
        if total is not None and target!=total:
            raise ValueError("分页期间记录总数有变，请重新读取")
        total=target
        skipped+=page.get("stats",{}).get("skipped",0)
        for x in part:
            if x.get("talker")!=room or not start<=x["create_time"]<end:
                raise ValueError("返回的群或时间与请求不一致")
            sid=x.get("server_id")
            if sid and sid in seen:
                raise ValueError("分页出现重复 server_id，请重新核对记录")
            if sid: seen.add(sid)
        rows.extend(part)
        if not info["has_more"]: break
        if not part or (total is not None and len(rows)>=total):
            raise ValueError("分页异常，无法确认完整性")
    if total is not None and total!=len(rows):
        raise ValueError("分页合计与查询总数不符")
    return rows,skipped

def compact(x, zone):
    c=x.get("content") or {}
    kind=next(iter(c),"Other")
    r={"time":dt.datetime.fromtimestamp(x["create_time"],zone).strftime("%H:%M:%S"),
       "name":x.get("sender_display_name") or x.get("sender") or "",
       "kind":kind,"text":c.get("Text",x.get("snippet") or "")}
    if kind=="Quote":
        q=c[kind]
        r.update(text=q.get("reply_text",""),reply_to=q.get("refer_sender",""),original=q.get("refer_content",""))
    return r

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--group",required=True)
    p.add_argument("--date",default="yesterday",help="YYYY-MM-DD | today | yesterday")
    p.add_argument("--tz",default="Asia/Singapore")
    p.add_argument("--out",required=True,type=Path,help="private intermediate JSONL file")
    a=p.parse_args()
    zone=ZoneInfo(a.tz)
    today=dt.datetime.now(zone).date()
    day={"today":today,"yesterday":today-dt.timedelta(days=1)}.get(a.date)
    if day is None: day=dt.date.fromisoformat(a.date)
    start=dt.datetime.combine(day,dt.time.min,tzinfo=zone)
    room=resolve(a.group)
    rows,skipped=collect(room,int(start.timestamp()),int((start+dt.timedelta(days=1)).timestamp()))
    if not rows:
        raise ValueError(f"{day} 返回 0 条，skipped={skipped}。请核实本机同步状态，不要使用旧稿。")
    os.umask(0o077)
    a.out.parent.mkdir(parents=True,exist_ok=True)
    with a.out.open("x",encoding="utf-8") as f:
        for x in rows:
            print(json.dumps(compact(x,zone),ensure_ascii=False),file=f)
    print(json.dumps(dict(date=str(day),tz=a.tz,group=a.group,count=len(rows),skipped=skipped,
                          file=str(a.out)),ensure_ascii=False))

if __name__=="__main__":
    try: main()
    except (ValueError,KeyError,OSError,subprocess.TimeoutExpired) as error:
        sys.exit(str(error))
