#!/usr/bin/env python3
"""Check the public session handoff from outside both application processes."""
import argparse
import os
import re
import subprocess
import time
import xml.etree.ElementTree as ET

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--serial", required=True, help="Authorized Android device serial")
parser.add_argument("--package", default="org.oms.signer", help="Installed application ID")
parser.add_argument("--kill-session", action="store_true", help="Also check unexpected session death on a debuggable build")
parser.add_argument("--freeze-seconds", type=int, default=0, help="Wait in a session to exercise a cached home process")
args = parser.parse_args()
adb = ["adb", "-s", args.serial]
dump_file = f"/sdcard/pigeon-session-{os.getpid()}.xml"


def run(*parts):
    return subprocess.check_output(adb + list(parts), text=True).strip()


def pid(name):
    result = subprocess.run(adb + ["shell", "pidof", name], capture_output=True, text=True)
    values = result.stdout.split()
    assert len(values) <= 1, f"multiple processes for {name}: {values}"
    return values[0] if values else None


def nodes():
    run("shell", "uiautomator", "dump", dump_file)
    return list(ET.fromstring(run("shell", "cat", dump_file)).iter("node"))


def find(label):
    return next((node for node in nodes() if label in (node.get("text"), node.get("content-desc"))), None)


def wait_for(check, message, seconds=20):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = check()
        if value is not None and value is not False:
            return value
        time.sleep(0.25)
    raise AssertionError(message)


def click(label):
    node = wait_for(lambda: find(label), "missing UI element: " + label)
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    run("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))


HOME_TITLE = "我的钱包"
CLEAN_END_NOTICE = "本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。"
INTERRUPTED_END_NOTICE = "离开应用后，本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。"
CRASH_END_NOTICE = "会话已中断，请重新开始。"


def return_home(main_pid, session_pid):
    wait_for(lambda: pid(args.package + ":session") is None, f"session process {session_pid} survived")
    assert pid(args.package) == main_pid, "home process changed"
    def home_nodes():
        current = nodes()
        return current if any(node.get("text") in (HOME_TITLE, "卡片工具") for node in current) else None
    return wait_for(home_nodes, "home did not return")


def open_card_tools_if_needed():
    if find("初始化新卡，贴卡识别，设置身份、PIN 并写入钱包") is None:
        click("卡片工具，管理已存卡片、初始化新卡与重置卡片")


def start_card_init_session():
    open_card_tools_if_needed()
    click("初始化新卡，贴卡识别，设置身份、PIN 并写入钱包")
    click("Satochip，0.12 / 0.16，协议 0.12 对应 Applet 0.5 · 协议 0.16 对应 Applet 0.1")
    wait_for(lambda: find("初始化卡片"), "card-init page did not appear")
    return wait_for(lambda: pid(args.package + ":session"), "session process missing")


def start_card_reset_session():
    open_card_tools_if_needed()
    click("重置卡片，清空卡内钱包与 PIN，恢复未设置状态")
    click("Satochip，0.12 / 0.16，协议 0.12 对应 Applet 0.5 · 协议 0.16 对应 Applet 0.1")
    wait_for(lambda: find("重置卡片"), "card-reset page did not appear")
    return wait_for(lambda: pid(args.package + ":session"), "session process missing")


try:
    run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
    wait_for(lambda: find(HOME_TITLE), "prepare the app home and camera permission before this check")
    main_pid = wait_for(lambda: pid(args.package), "home process missing")
    child = start_card_init_session()
    click("返回")
    home = return_home(main_pid, child)
    assert any(node.get("text") == CLEAN_END_NOTICE for node in home), "cleanup notice missing"

    # Tier C card-init IDENTIFY preserves the :session process across backgrounding.
    tier_c = start_card_init_session()
    assert tier_c != child, "a previous session process was reused"
    run("shell", "input", "keyevent", "KEYCODE_HOME")
    run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
    wait_for(lambda: find("初始化卡片"), "Tier C card-init session did not resume")
    assert pid(args.package + ":session") == tier_c, "Tier C session process did not survive backgrounding"
    click("返回")
    home = return_home(main_pid, tier_c)
    assert any(node.get("text") == CLEAN_END_NOTICE for node in home), "cleanup notice missing after Tier C return"

    # Tier A card-reset ends the :session process immediately on backgrounding and focus loss.
    second = start_card_reset_session()
    assert second != tier_c, "a previous session process was reused"
    run("shell", "input", "keyevent", "KEYCODE_HOME")
    run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
    home = return_home(main_pid, second)
    assert any(node.get("text") == INTERRUPTED_END_NOTICE for node in home), "interruption notice missing"

    shade = start_card_reset_session()
    run("shell", "cmd", "statusbar", "expand-notifications")
    wait_for(lambda: pid(args.package + ":session") is None, "Tier A session survived focus loss")
    run("shell", "cmd", "statusbar", "collapse")
    home = return_home(main_pid, shade)
    assert any(node.get("text") == INTERRUPTED_END_NOTICE for node in home), "focus loss interruption notice missing"

    if args.freeze_seconds:
        frozen = start_card_init_session()
        time.sleep(args.freeze_seconds)
        click("返回")
        home = return_home(main_pid, frozen)
        assert any(node.get("text") == CLEAN_END_NOTICE for node in home), "cleanup notice missing after cached session"

    if args.kill_session:
        third = start_card_init_session()
        run("shell", "run-as", args.package, "kill", "-9", third)
        home = return_home(main_pid, third)
        assert any(node.get("text") == CRASH_END_NOTICE for node in home), "unexpected death reported as a clean completion"
        fourth = start_card_init_session()
        run("shell", "run-as", args.package, "kill", "-9", main_pid)
        wait_for(lambda: pid(args.package + ":session") is None, "session survived its home process")
        run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
        wait_for(lambda: find(HOME_TITLE), "home did not recover after its process was killed")
        assert pid(args.package) != main_pid, "home process did not restart"

    print(f"PASS session handoff: main PID {main_pid}, Tier C PID {tier_c} preserved, Tier A PIDs {second}, {shade} exited")
    if args.kill_session:
        print(f"PASS unexpected session death: PID {third}, interrupted notice; home death also ended PID {fourth}")
    if args.freeze_seconds:
        print(f"PASS session PID {frozen} exited after {args.freeze_seconds}s with home PID {main_pid} retained")
finally:
    subprocess.run(adb + ["shell", "cmd", "statusbar", "collapse"], check=False, capture_output=True)
    subprocess.run(adb + ["shell", "rm", "-f", dump_file], check=False, capture_output=True)
