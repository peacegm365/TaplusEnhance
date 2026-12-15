#!/usr/bin/env python3
"""Fail the device-specific build if IInterceptor's ABI differs from the audited one."""
import pathlib
import re
import sys

EXPECTED = {
    'dispatchKeyEvent(Landroid/view/KeyEvent;Landroid/view/View;Landroid/app/Activity;)Z',
    'dispatchTouchEvent(Landroid/view/MotionEvent;Landroid/view/View;Landroid/app/Activity;)Z',
    'notifyActivityCreate()V', 'notifyActivityDestroy()V', 'notifyActivityPause()V',
    'notifyActivityResume()V', 'notifyActivityStart()V', 'notifyActivityStop()V',
    'notifyWebView(Landroid/view/View;Z)V',
    'onUiAgent(Landroid/os/Bundle;Lmiui/security/IUIAgentCallback;)V',
    'processRequest(Landroid/net/Uri;)V',
}
# rubens (OS2) and shennong (OS3) share these WebView/content callbacks.
RUBENS = (EXPECTED - {
    'onUiAgent(Landroid/os/Bundle;Lmiui/security/IUIAgentCallback;)V',
    'processRequest(Landroid/net/Uri;)V',
}) | {'notifyContentChange()V', 'setWebView(Landroid/view/View;Z)V'}


def main():
    if len(sys.argv) != 2:
        sys.exit('usage: check_interface.py <IInterceptor.smali>')
    text = pathlib.Path(sys.argv[1]).read_text(encoding='utf-8')
    methods = re.findall(r'^\.method public (?:abstract )?(\S+)', text, re.MULTILINE)
    if len(methods) == len(RUBENS) and set(methods) == RUBENS:
        print('IInterceptor ABI matches audited rubens/shennong callbacks')
    elif len(methods) == len(EXPECTED) and set(methods) == EXPECTED:
        print('IInterceptor ABI matches audited framework')
    else:
        sys.exit('IInterceptor ABI mismatch; build stopped: ' + repr(methods))

if __name__ == '__main__':
    main()
