#!/usr/bin/env python3
"""Reproducible visual and terminal workloads on the built-in Debian desktop.

No install, privilege, background daemon or generated files. Ctrl+C stops a run.
"""
import argparse
import datetime
import math
import os
import re
import sys
import time


def heartbeat(seconds):
    # Use the guest clock only. Compare against elapsed Android time by hand.
    period = 5
    def clock():
        return time.clock_gettime(time.CLOCK_BOOTTIME)

    started = last = clock()
    largest = 0.
    index = 0
    print("现在可以熄屏。请另看手机时间，Linux 时钟也可能暂停。", flush=True)
    while True:
        now = clock()
        stamp = datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='seconds')
        interval = now - last
        largest = max(largest, interval)
        index += 1
        print(f"{index:03}  {stamp}  Linux +{now - started:.1f} 秒   间隔 {interval:.1f} 秒", flush=True)
        if now - started >= seconds:
            break
        last = now
        time.sleep(min(period, max(0., started + seconds - now)))
    print(f"完成 {index} 次计数，最长间隔 {largest:.1f} 秒。请同时核对手机经过时间和任务是否仍在运行。")


def desktop(hz, seconds):
    # Move a single bar and progress indicator. Avoid whole-screen flashes.
    display_id = os.environ.get("DISPLAY", "")
    if not re.fullmatch(r":[0-9]+(?:\.[0-9]+)?", display_id):
        raise SystemExit("请在 CordiHost 的 Debian 桌面打开 XTerm 后运行。")
    from Xlib import X, display
    d = display.Display(display_id)
    try:
        screen = d.screen()
        geo = screen.root.get_geometry()
        w, h = 368, 156
        panel = screen.root.create_window(
            (geo.width - w) // 2, (geo.height - h) // 2, w, h, 0, X.CopyFromParent,
            background_pixel=0x11252a, override_redirect=1, event_mask=X.ButtonPressMask
        )
        try:
            dark, line, gentle, accent = (
                panel.create_gc(foreground=c) for c in (0x11252a, 0x28464c, 0x51716f, 0x76e3bc)
            )
            panel.map()
            panel.configure(stack_mode=X.Above)
            # The upper line shows refresh motion. The bottom line shows progress.
            for x in range(24, 345, 32):
                panel.fill_rectangle(gentle, x, 20, 1, 6)
            panel.fill_rectangle(line, 24, 125, 320, 5)
            d.sync()
            print(f"目标每秒 {hz} 次绘制，共 {seconds} 秒。轻点色块可停止。", flush=True)
            started = last = time.monotonic()
            requested = 0
            last_x = None
            worst_gap = 0.
            while True:
                if d.pending_events() and d.next_event().type == X.ButtonPress:
                    break
                now = time.monotonic()
                t = now - started
                if t >= seconds:
                    break
                worst_gap = max(worst_gap, now - last)
                last = now
                phase = (t / 2.0) % 1.0
                x = 24 + round(288 * (1 - abs(phase * 2 - 1)))
                if last_x is not None:
                    panel.fill_rectangle(dark, last_x, 38, 32, 70)
                panel.fill_rectangle(accent, x, 38, 32, 70)
                panel.fill_rectangle(gentle, 24, 125, 1 + int(t * 319 / seconds), 5)
                d.sync()
                requested += 1
                last_x = x
                # Skip missed deadlines. Never make up lost work in a burst.
                tick = math.floor((time.monotonic() - started) * hz) + 1
                time.sleep(max(0., started + tick / hz - time.monotonic()))
            duration = time.monotonic() - started
            print(f"Linux 完成 {requested} 次 X11 绘制，耗时 {duration:.2f} 秒，最长提交间隔 {worst_gap * 1000:.1f} 毫秒。")
            print("这是来宾绘制次数。手机的绘制次数和提交耗时请看桌面设置里的性能统计。")
        finally:
            panel.destroy()
            d.sync()
    finally:
        d.close()


def main():
    parser = argparse.ArgumentParser(description="CordiHost · Debian 终端与桌面的定时测试")
    parser.add_argument('test', choices=('power', 'display'), help='power 为终端计数，display 为 X11 移动色块')
    parser.add_argument('--seconds', type=int, help='测试秒数。默认计数 90 秒，桌面 15 秒')
    parser.add_argument('--hz', type=int, choices=(10, 15, 24, 30, 60), default=30, help='X11 目标绘制频率')
    args = parser.parse_args()
    graphical = args.test == 'display'
    seconds = args.seconds if args.seconds is not None else (15 if graphical else 90)
    limit = 60 if graphical else 1800
    if not 1 <= seconds <= limit:
        parser.error(f"请选择 1 至 {limit} 秒。")
    if graphical:
        desktop(args.hz, seconds)
    else:
        heartbeat(seconds)


if __name__ == '__main__':
    try:
        main()
    except KeyboardInterrupt:
        print("已停止。", file=sys.stderr)
