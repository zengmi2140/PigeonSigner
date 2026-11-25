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
parser.add_argument("--wallet", action="store_true", help="Also test focus loss after importing the public test vector")
parser.add_argument("--camera", action="store_true", help="Also test camera scanner shutdown and reopening")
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


def return_home(main_pid, session_pid):
    wait_for(lambda: pid(args.package + ":session") is None, f"session process {session_pid} survived")
    assert pid(args.package) == main_pid, "home process changed"
    def home_nodes():
        current = nodes()
        return current if any(node.get("text") == "Pigeon Signer" for node in current) else None
    return wait_for(home_nodes, "home did not return")


def start_session(type_prefix=True):
    click("临时助记词，仅在当次会话载入手机内存，切出应用即结束会话")
    wait_for(lambda: find("导入助记词"), "import page did not appear")
    child = wait_for(lambda: pid(args.package + ":session"), "session process missing")
    if type_prefix:
        click("输入助记词，使用应用内键盘逐词输入")
        click("字母 a")
    return child


try:
    run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
    wait_for(lambda: find("Pigeon Signer"), "prepare the app home and camera permission before this check")
    main_pid = wait_for(lambda: pid(args.package), "home process missing")
    child = start_session()
    click("退出本次使用")
    click("结束并返回")
    home = return_home(main_pid, child)
    assert any(node.get("text") == "本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。" for node in home), "cleanup notice missing"

    second = start_session()
    assert second != child, "a previous session process was reused"
    run("shell", "input", "keyevent", "KEYCODE_HOME")
    run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
    home = return_home(main_pid, second)
    assert any(node.get("text") == "离开应用后，本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。" for node in home), "interruption notice missing"

    shade = start_session()
    run("shell", "cmd", "statusbar", "expand-notifications")
    wait_for(lambda: pid(args.package + ":session") is None, "session survived focus loss")
    run("shell", "cmd", "statusbar", "collapse")
    return_home(main_pid, shade)

    if args.freeze_seconds:
        frozen = start_session()
        time.sleep(args.freeze_seconds)
        click("退出本次使用")
        click("结束并返回")
        home = return_home(main_pid, frozen)
        assert any(node.get("text") == "本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。" for node in home), "cleanup notice missing after cached session"

    if args.camera:
        camera = start_session(type_prefix=False)
        click("扫描种子二维码，SeedQR、CompactSeedQR 或助记词文本")
        wait_for(lambda: find("请只展示一个种子二维码。"), "seed scanner did not open")
        run("shell", "input", "keyevent", "KEYCODE_HOME")
        run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
        return_home(main_pid, camera)
        reopened = start_session(type_prefix=False)
        click("扫描种子二维码，SeedQR、CompactSeedQR 或助记词文本")
        wait_for(lambda: find("请只展示一个种子二维码。"), "seed scanner did not reopen")
        click("退出本次使用")
        click("结束并返回")
        return_home(main_pid, reopened)

    if args.wallet:
        wallet = start_session(type_prefix=False)
        click("输入助记词，使用应用内键盘逐词输入")
        for position in range(1, 13):
            prefix = "ab" if position < 12 else "abou"
            for letter in prefix:
                click("字母 " + letter)
            click(f"选择候选 1 · 第 {position} 词 · {len(prefix)} 个字母")
        click("确认并校验")
        click("不使用，继续使用助记词钱包")
        wait_for(lambda: find("73c5da0a"), "test vector fingerprint did not appear")
        click("一致，继续")
        click("继续")
        wait_for(lambda: find("当前钱包"), "wallet page did not appear")
        run("shell", "input", "keyevent", "KEYCODE_HOME")
        run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
        home = return_home(main_pid, wallet)
        assert any(node.get("text") == "离开应用后，本次会话已结束。已清理本次使用的助记词、PIN／PUK、钱包及交易信息。" for node in home), "wallet interruption notice missing"

    if args.kill_session:
        third = start_session()
        run("shell", "run-as", args.package, "kill", "-9", third)
        home = return_home(main_pid, third)
        assert any(node.get("text") == "会话已中断，请重新开始。" for node in home), "unexpected death reported as a clean completion"
        fourth = start_session()
        run("shell", "run-as", args.package, "kill", "-9", main_pid)
        wait_for(lambda: pid(args.package + ":session") is None, "session survived its home process")
        run("shell", "am", "start", "-W", "-n", args.package + "/org.oms.signer.MainActivity")
        wait_for(lambda: find("Pigeon Signer"), "home did not recover after its process was killed")
        assert pid(args.package) != main_pid, "home process did not restart"

    print(f"PASS session handoff: main PID {main_pid}, old session PIDs {child}, {second}, {shade}; explicit end, background and focus loss")
    if args.kill_session:
        print(f"PASS unexpected session death: PID {third}, interrupted notice; home death also ended PID {fourth}")
    if args.camera:
        print(f"PASS camera scanner page reopened after session PID {camera} exited")
    if args.wallet:
        print(f"PASS imported test wallet session PID {wallet} exited on background")
    if args.freeze_seconds:
        print(f"PASS session PID {frozen} exited after {args.freeze_seconds}s with home PID {main_pid} retained")
finally:
    subprocess.run(adb + ["shell", "cmd", "statusbar", "collapse"], check=False, capture_output=True)
    subprocess.run(adb + ["shell", "rm", "-f", dump_file], check=False, capture_output=True)
