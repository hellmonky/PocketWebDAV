"""Independent TCP NFSv3 verification. Requires JDK 17 and pyNfsClient==0.1.5."""
from pathlib import Path
import subprocess
import tempfile

from pyNfsClient import Mount, NFSv3


def success(result):
    assert isinstance(result, dict) and result.get("status") == 0, result
    value = result.get("resok")
    assert isinstance(value, dict), result
    return value


def verify():
    root = Path(__file__).resolve().parents[1]
    auth = {"flavor": 1, "machine_name": "verifier", "uid": 65534, "gid": 65534, "aux_gid": []}
    with tempfile.TemporaryDirectory(prefix="pocket-nfs-") as work:
        directory = Path(work)
        data = directory / "data"
        data.mkdir()
        sources = sorted((root / "core/src/main/java").rglob("*.java"))
        sources += [
            root / "core/src/test/java/dev/mobilewebdav/core/ProtocolTestStore.java",
            root / "tools/NfsInteropHarness.java",
        ]
        subprocess.run(["javac", "-d", work] + [str(p) for p in sources], check=True)
        server = subprocess.Popen(
            ["java", "-cp", work, "dev.mobilewebdav.core.NfsInteropHarness", str(data)],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
        )
        mount = nfs = None
        try:
            ports = server.stdout.readline().strip().split()
            assert len(ports) == 2, "NFS fixture did not start"
            nfs = NFSv3("127.0.0.1", int(ports[0]), 5, auth)
            mount = Mount("127.0.0.1", int(ports[1]), 5, auth)
            nfs.connect()
            mount.connect()
            result = mount.mnt("/Movies")
            assert isinstance(result, dict) and result.get("status") == 0, result
            root_handle = result.get("mountinfo", {}).get("fhandle")
            assert isinstance(root_handle, bytes) and root_handle
            listing = success(nfs.readdirplus(root_handle, cookie_verf="00000000"))
            entries = listing.get("reply", {}).get("entries", [])
            names = set()
            while entries:
                assert len(entries) == 1 and isinstance(entries[0], dict), entries
                entry = entries[0]
                names.add(entry.get("name"))
                entries = entry.get("nextentry", [])
            assert names == {b"large.mkv", "中文 空格+.mp4".encode()}, names
            assert listing.get("reply", {}).get("eof") is True
            file_handle = success(nfs.lookup(root_handle, "中文 空格+.mp4")).get("object", {}).get("data")
            assert isinstance(file_handle, bytes) and file_handle
            expected = bytes((i * 31 + 7) & 255 for i in range(512 * 1024 + 17))
            content = bytearray()
            while len(content) < len(expected):
                block = success(nfs.read(file_handle, len(content), 128 * 1024))
                chunk = block.get("data")
                assert isinstance(chunk, bytes) and chunk
                assert block.get("count") == len(chunk)
                content.extend(chunk)
            assert bytes(content) == expected
            for offset in [400000, 12, 200000, 0]:
                assert success(nfs.read(file_handle, offset, 97)).get("data") == expected[offset:offset + 97]
            large = success(nfs.lookup(root_handle, "large.mkv")).get("object", {}).get("data")
            assert isinstance(large, bytes) and large
            tail = success(nfs.read(large, 5 * 1024 * 1024 * 1024, 128))
            assert tail.get("data") == bytes([9, 8, 7, 6, 5])
            assert tail.get("eof") is True
            for result in [nfs.write(file_handle, 0, 1, "x", 0), nfs.remove(root_handle, "large.mkv")]:
                assert isinstance(result, dict) and result.get("status") == 30, result
            assert success(nfs.read(file_handle, 0, 97)).get("data") == expected[:97]
            success(nfs.fsinfo(root_handle))
            success(nfs.fsstat(root_handle))
            success(nfs.pathconf(root_handle))
            print("NFSv3 independent client: mount, Unicode listing, full video, repeated seek, >4 GiB, "
                  "read-only errors and filesystem metadata passed.")
        finally:
            if nfs is not None:
                nfs.disconnect()
            if mount is not None:
                mount.disconnect()
            server.stdin.close()
            server.wait(timeout=10)
            assert server.returncode == 0


if __name__ == "__main__":
    verify()
