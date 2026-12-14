#!/usr/bin/env python3
"""APK 打包结构体检：抓增量打包留下的对齐空洞与 dex 乱序。

背景：AGP 增量打包在 dex 重新切片后不重算 ZIP 条目布局，被挪动的 dex 原位留成空洞，
再经 zipalign 页对齐放大到 150~300KB。空洞是合法填充——签名、安装、unzip -tq 全通过，
唯一症状就是体积虚胖。本脚本从 ZIP 的 local header 直接算条目间空隙，绕开这些假绿。

判据（任一命中即判定为脏包）：
  1. 条目间空隙总和 > 100KB —— 正常包只有 so 库页对齐的 25~38KB 填充
  2. classes*.dex 的物理顺序不是字典序 —— clean 重建必为字典序

用法：python3 scripts/apk_integrity.py <apk>
输出：一行摘要；退出码 0 干净 / 1 检出空洞 / 2 文件不可读
"""
import os
import re
import struct
import sys
import zipfile

# ZIP local file header: sig, ver, flag, method, time, date, crc, csize, usize, fnlen, extralen
FMT = "<IHHHHHIIIHH"
SZ = struct.calcsize(FMT)
GAP_LIMIT = 100 * 1024  # 100KB：正常包 < 38KB，空洞包 > 250KB，中间留足余量


def main(path: str) -> int:
    try:
        data = open(path, "rb").read()
        with zipfile.ZipFile(path) as z:
            infos = sorted(z.infolist(), key=lambda i: i.header_offset)
        gaps = []
        for a, b in zip(infos, infos[1:]):
            fnlen, extralen = struct.unpack_from(FMT, data, a.header_offset)[-2:]
            data_end = a.header_offset + SZ + fnlen + extralen + a.compress_size
            gaps.append(b.header_offset - data_end)
        dex = [i.filename for i in infos if re.fullmatch(r"classes\d*\.dex", i.filename)]
    except Exception as e:  # noqa: BLE001 - 命令行工具，解析失败就明确报错
        print(f"APK 解析失败：{e}")
        return 2

    total_gap = sum(gaps)
    max_gap = max(gaps) if gaps else 0
    dex_ordered = dex == sorted(dex)
    dirty = total_gap > GAP_LIMIT or not dex_ordered
    verdict = "脏包" if dirty else "干净"
    print(
        f"{verdict}: 空隙总和 {total_gap:,} B（最大单处 {max_gap:,} B），"
        f"dex {len(dex)} 个 {'字典序' if dex_ordered else '乱序'}，文件 {os.path.getsize(path):,} B"
    )
    if not dex_ordered:
        print(f"  dex 物理顺序：{dex[:6]}{' …' if len(dex) > 6 else ''}")
    return 1 if dirty else 0


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("用法：python3 scripts/apk_integrity.py <apk>")
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
