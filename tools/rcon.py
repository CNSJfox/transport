"""Minimal RCON client: reads commands from a UTF-8 file, writes replies to a UTF-8 file.

Usage: python rcon.py <commands.txt> <out.txt>
Each non-empty line is one command; replies are separated by a line of dashes.
"""
import io
import socket
import struct
import sys

HOST = '127.0.0.1'
PORT = 25575
PASSWORD = 'harbor'


def pack(req_id, kind, body):
    payload = struct.pack('<ii', req_id, kind) + body.encode('utf-8') + b'\x00\x00'
    return struct.pack('<i', len(payload)) + payload


def recv_packet(sock):
    raw_len = sock.recv(4)
    if len(raw_len) < 4:
        raise RuntimeError('connection closed')
    length = struct.unpack('<i', raw_len)[0]
    data = b''
    while len(data) < length:
        chunk = sock.recv(length - len(data))
        if not chunk:
            raise RuntimeError('connection closed mid-packet')
        data += chunk
    req_id, kind = struct.unpack('<ii', data[:8])
    body = data[8:-2].decode('utf-8', 'replace')
    return req_id, kind, body


def main():
    with io.open(sys.argv[1], encoding='utf-8') as handle:
        commands = [line.rstrip('\n') for line in handle if line.strip()]
    replies = []
    with socket.create_connection((HOST, PORT), timeout=180) as sock:
        sock.sendall(pack(1, 3, PASSWORD))
        recv_packet(sock)
        for index, command in enumerate(commands, start=1):
            sock.sendall(pack(index, 2, command))
            _, _, body = recv_packet(sock)
            replies.append('> ' + command + '\n  [' + body + ']')
    with io.open(sys.argv[2], 'w', encoding='utf-8') as handle:
        handle.write('\n'.join(replies) + '\n')


if __name__ == '__main__':
    main()
