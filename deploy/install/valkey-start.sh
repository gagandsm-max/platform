#!/bin/sh
# Start the installed cache without putting its password on the process command line.
set -eu
password="$(tr -d '\r\n' < /run/platform/valkey.password)"
umask 077
{
  printf 'requirepass %s\n' "$password"
  printf 'appendonly yes\n'
} > /tmp/platform-valkey.conf
exec valkey-server /tmp/platform-valkey.conf
