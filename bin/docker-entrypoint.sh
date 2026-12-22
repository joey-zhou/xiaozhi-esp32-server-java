#!/bin/bash
# 容器以 root 起，把数据卷交给 app 用户后降权运行。
# 老版本以 root 身份写过的卷属主还是 root，不改的话降权后写不进去；只在属主不对时改一次
set -e

if [ "$(id -u)" = "0" ]; then
    for dir in /app/audio /app/uploads /app/logs; do
        if [ -d "$dir" ] && [ "$(stat -c %U "$dir")" != "app" ]; then
            chown -R app:app "$dir"
        fi
    done
    export HOME=/home/app
    exec setpriv --reuid=app --regid=app --init-groups "$@"
fi

exec "$@"
