# -*- coding: utf-8 -*-
"""
最小 SMB2 客户端，用于验证 SMBserver 的协议实现。

覆盖：NEGOTIATE / SESSION_SETUP(NTLMv2) / TREE_CONNECT /
      CREATE(目录) / QUERY_DIRECTORY / CREATE(文件) / WRITE / READ / CLOSE。

用法：
    python smb2_test_client.py <ip> <port> <share> <user> <password>
"""
import socket
import struct
import hashlib
import hmac
import sys
import os
import time

# ---------------------------------------------------------------- MD4


def md4(msg: bytes) -> bytes:
    def lrot(x, n):
        return ((x << n) | (x >> (32 - n))) & 0xFFFFFFFF

    def f(x, y, z):
        return (x & y) | ((~x & 0xFFFFFFFF) & z)

    def g(x, y, z):
        return (x & y) | (x & z) | (y & z)

    def h(x, y, z):
        return x ^ y ^ z

    ml = len(msg) * 8
    msg = msg + b'\x80'
    while len(msg) % 64 != 56:
        msg += b'\x00'
    msg += struct.pack('<Q', ml)

    a0, b0, c0, d0 = 0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476

    for off in range(0, len(msg), 64):
        x = struct.unpack('<16I', msg[off:off + 64])
        a, b, c, d = a0, b0, c0, d0

        for k0, k1, k2, k3 in ((0, 1, 2, 3), (4, 5, 6, 7), (8, 9, 10, 11), (12, 13, 14, 15)):
            a = lrot((a + f(b, c, d) + x[k0]) & 0xFFFFFFFF, 3)
            d = lrot((d + f(a, b, c) + x[k1]) & 0xFFFFFFFF, 7)
            c = lrot((c + f(d, a, b) + x[k2]) & 0xFFFFFFFF, 11)
            b = lrot((b + f(c, d, a) + x[k3]) & 0xFFFFFFFF, 19)

        for k0, k1, k2, k3 in ((0, 4, 8, 12), (1, 5, 9, 13), (2, 6, 10, 14), (3, 7, 11, 15)):
            a = lrot((a + g(b, c, d) + x[k0] + 0x5A827999) & 0xFFFFFFFF, 3)
            d = lrot((d + g(a, b, c) + x[k1] + 0x5A827999) & 0xFFFFFFFF, 5)
            c = lrot((c + g(d, a, b) + x[k2] + 0x5A827999) & 0xFFFFFFFF, 9)
            b = lrot((b + g(c, d, a) + x[k3] + 0x5A827999) & 0xFFFFFFFF, 13)

        for k0, k1, k2, k3 in ((0, 8, 4, 12), (2, 10, 6, 14), (1, 9, 5, 13), (3, 11, 7, 15)):
            a = lrot((a + h(b, c, d) + x[k0] + 0x6ED9EBA1) & 0xFFFFFFFF, 3)
            d = lrot((d + h(a, b, c) + x[k1] + 0x6ED9EBA1) & 0xFFFFFFFF, 9)
            c = lrot((c + h(d, a, b) + x[k2] + 0x6ED9EBA1) & 0xFFFFFFFF, 11)
            b = lrot((b + h(c, d, a) + x[k3] + 0x6ED9EBA1) & 0xFFFFFFFF, 15)

        a0 = (a0 + a) & 0xFFFFFFFF
        b0 = (b0 + b) & 0xFFFFFFFF
        c0 = (c0 + c) & 0xFFFFFFFF
        d0 = (d0 + d) & 0xFFFFFFFF

    return struct.pack('<4I', a0, b0, c0, d0)


# ---------------------------------------------------------------- SMB2

STATUS_NAMES = {
    0x00000000: 'STATUS_SUCCESS',
    0xC0000016: 'STATUS_MORE_PROCESSING_REQUIRED',
    0xC000006D: 'STATUS_LOGON_FAILURE',
    0xC00000CC: 'STATUS_BAD_NETWORK_NAME',
    0xC0000022: 'STATUS_ACCESS_DENIED',
    0xC0000034: 'STATUS_OBJECT_NAME_NOT_FOUND',
    0xC0000035: 'STATUS_OBJECT_NAME_COLLISION',
    0x80000006: 'STATUS_NO_MORE_FILES',
    0xC0000011: 'STATUS_END_OF_FILE',
    0xC00000BB: 'STATUS_NOT_SUPPORTED',
    0xC0000008: 'STATUS_INVALID_HANDLE',
}

CMD_NEGOTIATE = 0x0000
CMD_SESSION_SETUP = 0x0001
CMD_LOGOFF = 0x0002
CMD_TREE_CONNECT = 0x0003
CMD_TREE_DISCONNECT = 0x0004
CMD_CREATE = 0x0005
CMD_CLOSE = 0x0006
CMD_READ = 0x0008
CMD_WRITE = 0x0009
CMD_QUERY_DIRECTORY = 0x000E
CMD_QUERY_INFO = 0x0010

FLAG_SERVER_TO_REDIR = 0x00000001


def name_status(status):
    return STATUS_NAMES.get(status & 0xFFFFFFFF, '0x%08X' % (status & 0xFFFFFFFF))


class Smb2Client:
    def __init__(self, host, port, timeout=8.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        self.msg_id = 0
        self.session_id = 0
        self.tree_id = 0

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    # ------------------------------------------------ 底层收发

    def _recv_exact(self, size):
        chunks = []
        remaining = size
        while remaining > 0:
            data = self.sock.recv(remaining)
            if not data:
                raise ConnectionError('连接被服务器关闭')
            chunks.append(data)
            remaining -= len(data)
        return b''.join(chunks)

    def _recv_frame(self):
        header = self._recv_exact(4)
        length = (header[1] << 16) | (header[2] << 8) | header[3]
        return self._recv_exact(length)

    def _send_frame(self, payload):
        self.sock.sendall(b'\x00' + len(payload).to_bytes(3, 'big') + payload)

    def _build(self, command, body, tree_id=0, session_id=0):
        self.msg_id += 1
        header = struct.pack(
            '<4sHHIHHIIQIIQ16s',
            b'\xfeSMB', 64, 1, 0, command, 64, FLAG_SERVER_TO_REDIR & 0, 0,
            self.msg_id, 0, tree_id, session_id, b'\x00' * 16,
        )
        # 请求的 Flags 应为 0（不是 SERVER_TO_REDIR）
        header = bytearray(header)
        struct.pack_into('<I', header, 16, 0)
        return bytes(header) + body

    def call(self, command, body, tree_id=None, session_id=None):
        tree = self.tree_id if tree_id is None else tree_id
        sess = self.session_id if session_id is None else session_id
        self._send_frame(self._build(command, body, tree, sess))
        resp = self._recv_frame()
        status = struct.unpack_from('<I', resp, 8)[0]
        if status == 0:
            pass
        tree_id_resp = struct.unpack_from('<I', resp, 36)[0]
        session_resp = struct.unpack_from('<Q', resp, 40)[0]
        return status, resp[64:], tree_id_resp, session_resp

    # ------------------------------------------------ 命令

    def negotiate(self):
        dialects = [0x0210, 0x0202]
        body = struct.pack('<HHHH', 36, len(dialects), 1, 0)
        body += struct.pack('<I', 0)
        body += b'\x11' * 16
        body += struct.pack('<Q', 0)
        body += struct.pack('<%dH' % len(dialects), *dialects)
        status, resp, _, _ = self.call(CMD_NEGOTIATE, body, 0, 0)
        if status != 0:
            raise RuntimeError('NEGOTIATE 失败：%s' % name_status(status))
        dialect = struct.unpack_from('<H', resp, 4)[0]
        return dialect

    def session_setup(self, blob):
        sec_offset = 64 + 24
        body = struct.pack('<HBBIIHHQ', 25, 0, 0, 0, 0, sec_offset, len(blob), 0)
        body += blob
        return self.call(CMD_SESSION_SETUP, body, 0, self.session_id)

    def tree_connect(self, path):
        encoded = path.encode('utf-16-le')
        body = struct.pack('<HHHH', 9, 0, 64 + 8, len(encoded)) + encoded
        status, resp, tree_id, _ = self.call(CMD_TREE_CONNECT, body, 0, self.session_id)
        if status == 0:
            self.tree_id = tree_id
        return status, tree_id

    def create(self, name, directory=False, disposition=1, access=0x0012019F, create_options=None):
        encoded = name.encode('utf-16-le')
        if create_options is None:
            create_options = 0x00000001 if directory else 0x00000040
        body = struct.pack('<HBBI', 57, 0, 0, 2)
        body += struct.pack('<Q', 0)
        body += struct.pack('<Q', 0)
        body += struct.pack('<I', access)
        body += struct.pack('<I', 0x80)
        body += struct.pack('<I', 7)
        body += struct.pack('<I', disposition)
        body += struct.pack('<I', create_options)
        body += struct.pack('<HH', 64 + 56, len(encoded))
        body += struct.pack('<II', 0, 0)
        body += encoded
        status, resp, _, _ = self.call(CMD_CREATE, body)
        if status != 0:
            return status, None
        return status, resp[64:80]

    def close_handle(self, file_id):
        body = struct.pack('<HHI', 24, 0, 0) + file_id
        return self.call(CMD_CLOSE, body)[0]

    def write(self, file_id, offset, data):
        data_offset = 64 + 48
        body = struct.pack('<HH', 49, data_offset)
        body += struct.pack('<I', len(data))
        body += struct.pack('<Q', offset)
        body += file_id
        body += struct.pack('<I', 0)
        body += struct.pack('<I', 0)
        body += struct.pack('<HH', 0, 0)
        body += struct.pack('<I', 0)
        body += data
        status, resp, _, _ = self.call(CMD_WRITE, body)
        count = struct.unpack_from('<I', resp, 4)[0] if status == 0 else 0
        return status, count

    def read(self, file_id, offset, length):
        body = struct.pack('<HBB', 49, 0, 0)
        body += struct.pack('<I', length)
        body += struct.pack('<Q', offset)
        body += file_id
        body += struct.pack('<IIIHH', 0, 0, 0, 0, 0)
        status, resp, _, _ = self.call(CMD_READ, body)
        if status != 0:
            return status, b''
        data_offset = resp[2]
        data_length = struct.unpack_from('<I', resp, 4)[0]
        data = resp[data_offset - 64:data_offset - 64 + data_length]
        return status, data

    def query_directory(self, file_id, pattern='*', info_class=0x25):
        encoded = pattern.encode('utf-16-le')
        body = struct.pack('<HBB', 33, info_class, 0)
        body += struct.pack('<I', 0)
        body += file_id
        body += struct.pack('<HH', 64 + 32, len(encoded))
        body += struct.pack('<I', 65536)
        body += encoded
        status, resp, _, _ = self.call(CMD_QUERY_DIRECTORY, body)
        if status != 0:
            return status, []
        out_len = struct.unpack_from('<I', resp, 4)[0]
        offset_in_resp = struct.unpack_from('<H', resp, 2)[0]
        data = resp[offset_in_resp - 64:offset_in_resp - 64 + out_len]
        return status, parse_dir_entries(data, info_class)


OFFSET_ENTRIES = {
    0x01: ('<II', 64),
    0x03: ('<IIQQQQQQIII', 94),
    0x25: ('<IIQQQQQQII', 94),
    0x26: ('<IIQQQQQQII', 94),
}


def parse_dir_entries(data, info_class):
    entries = []
    offset = 0
    while offset + 8 <= len(data):
        next_offset = struct.unpack_from('<I', data, offset)[0]
        if info_class == 0x25:
            name_len = struct.unpack_from('<I', data, offset + 60)[0]
            name_start = offset + 102
        elif info_class == 0x03:
            name_len = struct.unpack_from('<I', data, offset + 60)[0]
            name_start = offset + 94
        elif info_class == 0x26:
            name_len = struct.unpack_from('<I', data, offset + 60)[0]
            name_start = offset + 76
        else:
            name_len = struct.unpack_from('<I', data, offset + 60)[0]
            name_start = offset + 64
        name = data[name_start:name_start + name_len].decode('utf-16-le', errors='replace')
        size = struct.unpack_from('<Q', data, offset + 40)[0]
        attrs = struct.unpack_from('<I', data, offset + 56)[0]
        entries.append((name, size, attrs))
        if next_offset == 0:
            break
        offset += next_offset
    return entries


# ---------------------------------------------------------------- NTLM


def ntlm_type1():
    flags = 0xE2088297
    msg = b'NTLMSSP\x00' + struct.pack('<I', 1) + struct.pack('<I', flags)
    msg += struct.pack('<HHI', 0, 0, 0)      # domain
    msg += struct.pack('<HHI', 0, 0, 0)      # workstation
    return msg


def parse_type2(msg):
    if msg[:8] != b'NTLMSSP\x00':
        raise ValueError('不是 NTLMSSP 消息')
    if struct.unpack_from('<I', msg, 8)[0] != 2:
        raise ValueError('不是 CHALLENGE 消息')
    server_challenge = msg[24:32]
    ti_len = struct.unpack_from('<H', msg, 40)[0]
    ti_offset = struct.unpack_from('<I', msg, 44)[0]
    target_info = msg[ti_offset:ti_offset + ti_len]
    return server_challenge, target_info


def ntlm_type3(username, password, domain, server_challenge, target_info):
    nt_hash = md4(password.encode('utf-16-le'))
    v2_hash = hmac.new(nt_hash, (username.upper() + domain).encode('utf-16-le'), hashlib.md5).digest()

    client_challenge = os.urandom(8)
    timestamp = int((time.time() + 11644473600) * 10000000)
    blob = b'\x01\x01' + b'\x00' * 6
    blob += struct.pack('<Q', timestamp)
    blob += client_challenge
    blob += b'\x00' * 4
    blob += target_info
    blob += b'\x00' * 4

    nt_proof = hmac.new(v2_hash, server_challenge + blob, hashlib.md5).digest()
    nt_response = nt_proof + blob
    lm_response = hmac.new(v2_hash, server_challenge + client_challenge, hashlib.md5).digest() + client_challenge

    domain_bytes = domain.upper().encode('utf-16-le')
    user_bytes = username.encode('utf-16-le')
    workstation = 'PYTEST'.encode('utf-16-le')

    payload_offset = 64
    lm_off = payload_offset
    nt_off = lm_off + len(lm_response)
    dom_off = nt_off + len(nt_response)
    usr_off = dom_off + len(domain_bytes)
    ws_off = usr_off + len(user_bytes)

    lm_entry = struct.pack('<HHI', len(lm_response), len(lm_response), lm_off)
    nt_entry = struct.pack('<HHI', len(nt_response), len(nt_response), nt_off)
    dom_entry = struct.pack('<HHI', len(domain_bytes), len(domain_bytes), dom_off)
    user_entry = struct.pack('<HHI', len(user_bytes), len(user_bytes), usr_off)
    ws_entry = struct.pack('<HHI', len(workstation), len(workstation), ws_off)
    session_key = struct.pack('<HHI', 0, 0, 0)

    payload = lm_response + nt_response + domain_bytes + user_bytes + workstation
    flags = 0xE2088297
    msg = b'NTLMSSP\x00' + struct.pack('<I', 3)
    msg += lm_entry + nt_entry + dom_entry + user_entry + ws_entry + session_key
    msg += struct.pack('<I', flags)
    msg += payload
    return msg


def find_ntlm(blob):
    idx = blob.find(b'NTLMSSP\x00')
    if idx < 0:
        return None
    return blob[idx:]


# ---------------------------------------------------------------- 主流程


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else '127.0.0.1'
    port = int(sys.argv[2]) if len(sys.argv) > 2 else 4450
    share = sys.argv[3] if len(sys.argv) > 3 else 'smbtest'
    user = sys.argv[4] if len(sys.argv) > 4 else 'tester'
    password = sys.argv[5] if len(sys.argv) > 5 else 'Passw0rd!'

    client = Smb2Client(host, port)
    ok = True
    try:
        dialect = client.negotiate()
        print('[OK]   NEGOTIATE 方言=0x%04X' % dialect)

        status, resp, _, _ = client.session_setup(ntlm_type1())
        if status != 0xC0000016:
            print('[FAIL] SESSION_SETUP type1 期望 MORE_PROCESSING_REQUIRED，实际 %s' % name_status(status))
            return 1
        challenge_msg = find_ntlm(resp)
        if challenge_msg is None:
            print('[FAIL] 响应中找不到 NTLMSSP CHALLENGE')
            return 1
        server_challenge, target_info = parse_type2(challenge_msg)
        print('[OK]   SESSION_SETUP 收到 CHALLENGE (%d 字节 target info)' % len(target_info))

        status, resp, _, session_id = client.session_setup(ntlm_type3(user, password, 'WORKGROUP', server_challenge, target_info))
        if status != 0:
            print('[FAIL] 认证失败：%s' % name_status(status))
            return 1
        client.session_id = session_id
        print('[OK]   认证成功，SessionId=0x%016X' % session_id)

        status, tree_id = client.tree_connect('\\\\%s\\%s' % (host, share))
        if status != 0:
            print('[FAIL] TREE_CONNECT 失败：%s' % name_status(status))
            return 1
        print('[OK]   TREE_CONNECT 共享=%s TreeId=%d' % (share, tree_id))

        status, dir_id = client.create('', directory=True, access=0x00100081)
        if status != 0:
            print('[FAIL] CREATE(目录) 失败：%s' % name_status(status))
            return 1
        print('[OK]   CREATE 根目录')

        status, entries = client.query_directory(dir_id)
        if status != 0:
            print('[FAIL] QUERY_DIRECTORY 失败：%s' % name_status(status))
            ok = False
        else:
            print('[OK]   QUERY_DIRECTORY %d 个条目' % len(entries))
            for name, size, attrs in entries[:10]:
                kind = 'DIR ' if attrs & 0x10 else 'FILE'
                print('         %s %-30s %d 字节' % (kind, name, size))
        client.close_handle(dir_id)

        payload = b'SMB2 write test ' + os.urandom(4).hex().encode() + b'\n'
        status, file_id = client.create('hello_from_pc.txt', disposition=5)
        if status != 0:
            print('[FAIL] CREATE(文件) 失败：%s' % name_status(status))
            return 1
        print('[OK]   CREATE 文件 hello_from_pc.txt')

        status, written = client.write(file_id, 0, payload)
        if status != 0 or written != len(payload):
            print('[FAIL] WRITE 失败：%s written=%d' % (name_status(status), written))
            return 1
        print('[OK]   WRITE %d 字节' % written)

        status, data = client.read(file_id, 0, 4096)
        if status != 0 or data != payload:
            print('[FAIL] READ 不一致：%s' % name_status(status))
            print('        期望 %r' % payload)
            print('        实际 %r' % data)
            return 1
        print('[OK]   READ 回读一致：%r' % data.decode('utf-8', 'replace').strip())

        client.close_handle(file_id)

        status, dir_id = client.create('', directory=True, access=0x00100081)
        status, entries = client.query_directory(dir_id)
        names = [e[0] for e in entries]
        if 'hello_from_pc.txt' in names:
            print('[OK]   目录里能看到刚创建的文件')
        else:
            print('[WARN] 目录列表里没有 hello_from_pc.txt：%s' % names)
            ok = False
        client.close_handle(dir_id)

        client.call(CMD_LOGOFF, struct.pack('<HH', 4, 0))
        print('[OK]   LOGOFF')
    finally:
        client.close()

    print('\n结果：%s' % ('全部通过' if ok else '有失败项'))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
