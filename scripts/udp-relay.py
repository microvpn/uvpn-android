#!/usr/bin/env python3
# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 Clavenza Srl
#
# udp-relay.py — carry UDP between the host's network and a test network
# namespace, for the e2e scripts' real-device mode.
#
# A socket stays in the network namespace it was created in, and a Unix
# socket path reaches across namespaces, so two halves meet over Unix
# datagram sockets in DIR:
#
#   host PORT...  (host namespace) binds UDP PORT on every address and
#                 hands each datagram to the namespace half; replies go
#                 back to the last sender (one client per port)
#   ns PORT...    (test namespace) sends each datagram from DIR to
#                 127.0.0.1:PORT, where the test server listens
#
# Usage: udp-relay.py host|ns DIR PORT...

import os
import select
import socket
import sys


def unix_sock(path):
    try:
        os.unlink(path)
    except FileNotFoundError:
        pass
    s = socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM)
    s.bind(path)
    return s


def send(sock, data, dest):
    try:
        sock.sendto(data, dest)
    except OSError:
        pass    # the other half is not up yet, or the client left


def main():
    side, d, ports = sys.argv[1], sys.argv[2], [int(p) for p in sys.argv[3:]]
    peer = 'ns' if side == 'host' else 'host'
    udp, unix, client = {}, {}, {}
    for p in ports:
        unix[p] = unix_sock(os.path.join(d, '%s-%d' % (side, p)))
        u = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        if side == 'host':
            u.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            u.bind(('0.0.0.0', p))
        else:
            u.connect(('127.0.0.1', p))
        udp[p] = u
    by_fd = {}
    for p in ports:
        by_fd[udp[p].fileno()] = ('udp', p)
        by_fd[unix[p].fileno()] = ('unix', p)
    while True:
        for fd in select.select(list(by_fd), [], [])[0]:
            kind, p = by_fd[fd]
            if kind == 'udp':
                try:
                    data, addr = udp[p].recvfrom(65535)
                except OSError:
                    continue    # ICMP unreachable from a server not up yet
                client[p] = addr
                send(unix[p], data, os.path.join(d, '%s-%d' % (peer, p)))
            else:
                data = unix[p].recv(65535)
                if side == 'host':
                    if p in client:
                        send(udp[p], data, client[p])
                else:
                    try:
                        udp[p].send(data)
                    except OSError:
                        pass


if __name__ == '__main__':
    main()
