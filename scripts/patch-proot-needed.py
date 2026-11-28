#!/usr/bin/env python3
"""把 PRoot 二进制的 DT_NEEDED 从 libtalloc.so.2 改成 libtalloc.so。

为什么必须改：
  Android 只会把 nativeLibraryDir 里"文件名匹配 lib*.so"的文件解出来，
  而且 linker 按 DT_NEEDED 里的名字精确查找。Termux 的 proot 链接的是
  libtalloc.so.2，这个名字在 APK 里会被 aapt 丢掉（后缀 .2 不是 .so）。
  改成 libtalloc.so 之后两边对齐，实测能正常 exec。

用法：patch-proot-needed.py <libproot.so>
"""

import sys

OLD = b"libtalloc.so.2\x00"
NEW = b"libtalloc.so\x00\x00\x00"


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: patch-proot-needed.py <libproot.so>", file=sys.stderr)
        return 2
    path = sys.argv[1]
    data = bytearray(open(path, "rb").read())
    idx = data.find(OLD)
    if idx < 0:
        if data.find(NEW) >= 0:
            print("already patched:", path)
            return 0
        print("DT_NEEDED libtalloc.so.2 not found in", path, file=sys.stderr)
        return 1
    data[idx:idx + len(OLD)] = NEW
    open(path, "wb").write(data)
    print("patched DT_NEEDED at offset", idx, "->", path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
