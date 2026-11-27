#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
快手 TV 数据源验证脚本 (2026 实测版)

用途：验证快手 GraphQL 推荐流链路，为 TV 版 APK 提供数据源。

链路（2026 实测可用）：
  端点：https://www.kuaishou.com/graphql  (POST)
  查询：visionNewRecoFeed(page:$page) —— 免签名 / 免 Cookie / 免登录
  直链：photoUrl (video/mp4, 支持 HTTP Range)

注意：
  - videoRatio = 宽/高。0.5625=9:16 竖屏，>1 为横屏
  - 详情接口 visionVideoDetail 触发验证码，单视频回源靠本地缓存

用法：
  python3 kuaishou_probe.py feed [--page 1] [--json out.json]
  python3 kuaishou_probe.py probe-url <photoUrl>
"""
import argparse
import json
import requests

GRAPHQL_URL = "https://www.kuaishou.com/graphql"
PC_UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
         "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
HEADERS = {"User-Agent": PC_UA, "Content-Type": "application/json",
           "Accept": "application/json", "Referer": "https://www.kuaishou.com/"}

FEED_QUERY = """
query visionNewRecoFeed($page: String) {
  visionNewRecoFeed(page: $page) {
    result
    feeds {
      photo {
        __typename
        ... on PhotoEntity {
          id caption duration coverUrl photoUrl videoRatio likeCount viewCount
        }
      }
      author { id name }
    }
  }
}
""".strip()


def get_feed(page=1):
    r = requests.post(GRAPHQL_URL, json={"query": FEED_QUERY,
                      "variables": {"page": str(page)}}, headers=HEADERS, timeout=20)
    data = r.json()
    if data.get("errors"):
        raise RuntimeError(f"GraphQL 错误: {data['errors']}")
    feeds = ((data.get("data") or {}).get("visionNewRecoFeed") or {}).get("feeds") or []
    videos = []
    for f in feeds:
        photo = f.get("photo") or {}
        if photo.get("__typename") != "PhotoEntity":
            continue
        ratio = photo.get("videoRatio") or 0
        if ratio >= 1:
            w, h = 1080, int(1080 / ratio)
        elif ratio > 0:
            w, h = int(1080 * ratio), 1080
        else:
            w, h = 0, 0
        videos.append({
            "id": photo.get("id"),
            "title": photo.get("caption") or "",
            "author": (f.get("author") or {}).get("name") or "",
            "duration_ms": photo.get("duration") or 0,
            "width": w, "height": h,
            "orientation": "横屏" if w >= h else "竖屏",
            "cover": photo.get("coverUrl"),
            "play_url": photo.get("photoUrl"),
            "like_count": photo.get("likeCount"),
            "view_count": photo.get("viewCount"),
            "source": "kuaishou_graphql",
        })
    return videos


def print_video(v, i):
    print(f"[{i}] {v['orientation']} {v['width']}x{v['height']} "
          f"{v['duration_ms']/1000:.0f}s | {v['title'][:40]}")
    print(f"    ID={v['id']} 作者={v['author']}")
    print(f"    直链={v['play_url'][:90] if v['play_url'] else '-'}")


def main():
    ap = argparse.ArgumentParser(description="快手 TV 数据源验证")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p1 = sub.add_parser("feed", help="获取推荐流")
    p1.add_argument("--page", type=int, default=1)
    p1.add_argument("--json", help="输出到 JSON")
    p2 = sub.add_parser("probe-url", help="测试直链可播性")
    p2.add_argument("url")
    args = ap.parse_args()

    if args.cmd == "feed":
        vids = get_feed(args.page)
        land = sum(1 for v in vids if v["orientation"] == "横屏")
        print(f"第 {args.page} 页：{len(vids)} 条，横屏 {land} 条\n")
        for i, v in enumerate(vids, 1):
            print_video(v, i)
        if args.json:
            with open(args.json, "w", encoding="utf-8") as f:
                json.dump(vids, f, ensure_ascii=False, indent=2)
            print(f"\n已写入 {args.json}")
    elif args.cmd == "probe-url":
        r = requests.get(args.url, headers={"User-Agent": PC_UA,
                         "Range": "bytes=0-1023"}, stream=True, timeout=15)
        print(f"status={r.status_code} content-type={r.headers.get('content-type')} "
              f"content-length={r.headers.get('content-length')}")
        r.close()


if __name__ == "__main__":
    main()
