#!/usr/bin/env python3
"""Add media handling at the stock client's selected-result points."""
import pathlib
import re
import sys
from patch_factory import replace_once


def edit(path, before, after):
    path.write_text(replace_once(path.read_text(), before, after))


def add_layout_attach(interceptor):
    text = interceptor.read_text()
    start = text.index('.method public constructor <init>(Landroid/app/Activity;)V\n')
    end = text.index('.end method', start)
    ctor = text[start:end]
    # The OEM constructor reuses both parameter registers later in its body.
    # Attach while p0/p1 still hold the interceptor and its Activity.
    activity_store = re.search(
        r'^    iput-object p1, p0, Lcom/miui/contentcatcher/Interceptor;->\w+:Landroid/app/Activity;\n',
        ctor, re.MULTILINE)
    if activity_store is None:
        raise ValueError('Constructor does not store the original Activity parameter')
    anchor = activity_store.group(0)
    patched = replace_once(ctor, anchor, anchor + '''
    invoke-static/range {p0 .. p1}, Lcom/taplus/inject/PickedMedia;->attachLayout(Ljava/lang/Object;Landroid/app/Activity;)V
''')
    interceptor.write_text(text[:start] + patched + text[end:])


def add_health(interceptor):
    add_layout_attach(interceptor)
    with interceptor.open('a') as output:
        output.write('''
.method public final taplusHealth(J)J
    .locals 2
    invoke-static {p0, p1, p2}, Lcom/taplus/inject/ClientHealth;->ping(Ljava/lang/Object;J)J
    move-result-wide v0
    return-wide v0
.end method
''')


def shennong_class(root, package, name):
    # Apktool adds .1 on case-insensitive storage (I0/i0 and V0/v0 coexist).
    for folder in (package, package + '.1'):
        path = root / folder / (name + '.smali')
        if path.is_file() and path.read_text().splitlines()[0].endswith(f' L{package}/{name};'):
            return path
    raise ValueError(f'Missing AES class L{package}/{name};')


def patch_original_dispatch(interceptor, listener, dispatch):
    # Both legacy callback clients pass the original event to the OEM detector.
    header = '''.method public final dispatchTouchEvent(Landroid/view/MotionEvent;Landroid/view/View;Landroid/app/Activity;)Z
    .locals 1'''
    edit(interceptor, header, header.replace('.locals 1', '.locals 2'))
    edit(interceptor, dispatch, '''    invoke-static {p1}, Lcom/taplus/inject/PickedMedia;->touch(Landroid/view/MotionEvent;)V
''' + dispatch + f'''

    iget-boolean v0, v0, {listener}->taplusHoldPending:Z
    iget-object v1, p0, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {{v1, p1, p2, v0}}, Lcom/taplus/inject/ClientHealth;->gateAppHold(Landroid/app/Activity;Landroid/view/MotionEvent;Landroid/view/View;Z)Z
    move-result v0
    if-nez v0, :cond_2''')


def patch(root):
    base = root / 'com/miui/contentcatcher'
    interceptor = base / 'Interceptor.smali'
    text = interceptor.read_text()
    # shennong (OS3, AES 3.1.2) shares the rubens callbacks but not its client layout.
    shennong = False
    if all(method in text for method in (
            '.method public final notifyContentChange()V',
            '.method public final setWebView(Landroid/view/View;Z)V')):
        if '.field public d:Lu1/a;' in text:
            patch_rubens(root, base, interceptor)
            add_health(interceptor)
            return
        if '.field public d:Lv0/a;' not in text or '.field public final e:LZ/c;' not in text:
            raise ValueError('Unsupported AES listener for notifyContentChange/setWebView')
        shennong = True
    # Resolve the fetcher in the same loader as the module client, not the APK loader.
    fetcher = shennong_class(root, 'i0', 'b') if shennong else root / 'm/c.smali'
    edit(fetcher, '''    const-string v5, "com.miui.catcherpatch.ViewContentFetcher"

    invoke-virtual {v1}, Landroid/content/Context;->getClassLoader()Ljava/lang/ClassLoader;

    move-result-object v1

    const/4 v6, 0x1

    invoke-static {v5, v6, v1}, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;

    move-result-object v1''', '''    const-class v1, Lcom/miui/catcherpatch/ViewContentFetcher;''')
    if shennong:
        listener_type = 'Lv0/a;'
        listener = shennong_class(root, 'v0', 'a')
        handler = shennong_class(root, 'v0', 'a$a')
        press = 'n'
        patch_original_dispatch(interceptor, listener_type,
            '    invoke-virtual {v0, p2, p1}, Lv0/a;->c(Landroid/view/View;Landroid/view/MotionEvent;)V')
    else:
        listener_type = 'Lu/a;'
        listener = root / 'u/a.smali'
        handler = root / 'u/a$a.smali'
        press = 'l'
        touch = '    :cond_0\n    invoke-static {p1}, Landroid/view/MotionEvent;->obtain(Landroid/view/MotionEvent;)Landroid/view/MotionEvent;'
        edit(interceptor, touch, touch.replace('    invoke-static',
            '    invoke-static {p1}, Lcom/taplus/inject/PickedMedia;->touch(Landroid/view/MotionEvent;)V\n    invoke-static', 1))
        # Gate the app event after the OEM detector has processed its own copy.
        edit(interceptor, '''    invoke-virtual {v2, v1, p2}, Lu/a;->c(Landroid/view/MotionEvent;Landroid/view/View;)V

    invoke-virtual {v1}, Landroid/view/MotionEvent;->getAction()I''', '''    invoke-virtual {v2, v1, p2}, Lu/a;->c(Landroid/view/MotionEvent;Landroid/view/View;)V

    iget-boolean v2, v2, Lu/a;->taplusHoldPending:Z
    iget-object v3, p0, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v3, p1, p2, v2}, Lcom/taplus/inject/ClientHealth;->gateAppHold(Landroid/app/Activity;Landroid/view/MotionEvent;Landroid/view/View;Z)Z
    move-result v2
    if-nez v2, :cond_2

    invoke-virtual {v1}, Landroid/view/MotionEvent;->getAction()I''')
    edit(listener, '# instance fields', '# instance fields\n.field public taplusHoldPending:Z')
    reset = '''.method public final a()V
    .locals 6

    const/4 v0, 0x0'''
    edit(listener, reset, reset + f'\n    iput-boolean v0, p0, {listener_type}->taplusHoldPending:Z')
    # Only the two-finger branch stores v2 here. Keep the stock single-finger delay.
    store_view = f'    iput-object v2, v0, {listener_type}->q:Landroid/view/View;'
    obtain = '    invoke-static {}, Landroid/os/Message;->obtain()Landroid/os/Message;'
    edit(listener, store_view + '\n\n' + obtain, store_view + f'''

    const/4 v3, 0x1
    iput-boolean v3, v0, {listener_type}->taplusHoldPending:Z
    invoke-static {{v8, v5}}, Lcom/taplus/inject/ClientHealth;->stationaryHoldDelay(Landroid/app/Activity;I)I
    move-result v5

''' + obtain)
    capture = f'''    iget-object v3, p0, {listener_type}->m:Landroid/graphics/PointF;

    invoke-virtual {{v1, p1, v3, v2}}, Lcom/miui/contentcatcher/Interceptor;->{press}(Landroid/graphics/PointF;Landroid/graphics/PointF;Landroid/view/View;)Z'''
    edit(handler, capture, f'''    iget v3, p0, {listener_type}->f:I
    const/4 v2, 0x2
    if-ne v3, v2, :taplus_hold_complete
    iget-object v3, p0, {listener_type}->o:Landroid/app/Activity;
    invoke-static {{v3}}, Lcom/taplus/inject/ClientHealth;->acceptAppHold(Landroid/app/Activity;)V

    :taplus_hold_complete
    iget-object v2, p0, {listener_type}->q:Landroid/view/View;
''' + capture)
    gesture = '    move-object/from16 v8, p1\n\n    move-object/from16 v2, p3'
    edit(interceptor, gesture, '    invoke-static {}, Lcom/taplus/inject/PickedMedia;->longPress()V\n' + gesture)
    result_type = 'Lcom/miui/contentcatcher/Interceptor$e;' if shennong else 'Lcom/miui/contentcatcher/Interceptor$d;'
    submitter = 'LZ/c;' if shennong else 'Ld/c;'
    selected = f'    iget-object v1, v3, {result_type}->b:Landroid/os/Bundle;'
    submit = f'    invoke-virtual {{v0, v1}}, {submitter}->f(Landroid/os/Bundle;)V'
    edit(interceptor, selected + '\n\n' + submit, selected + f'''

    iget-object v4, v3, {result_type}->a:Landroid/view/View;
    iget-object v5, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {{v5, v4, v1, v7}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V

''' + submit)
    add_health(interceptor)
    aurora = '.field public final t:Lmiui/contentcatcher/IViewContentFetcher;' in text
    rodin = '.field public final s:Lmiui/contentcatcher/IViewContentFetcher;' in text
    if aurora or rodin:
        self_draw = '''    if-nez v0, :cond_6

    goto :goto_1

    :cond_6
    invoke-virtual {v0, v14}, Landroid/os/Bundle;->getBoolean(Ljava/lang/String;)Z'''
        edit(interceptor, self_draw, '''    iget-object v1, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v1, v8, v0}, Lcom/taplus/inject/PickedMedia;->attachmentResult(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;)Landroid/os/Bundle;
    move-result-object v0

''' + self_draw)
    # shennong has the leaf fetcher as well as the direct hit path below.
    if aurora or rodin or shennong:
        leaf_method = 'b' if shennong else 'a'
        leaf = f'''.method public final {leaf_method}(Landroid/view/View;Ljava/util/ArrayList;I)V
    .locals 6'''
        edit(interceptor, leaf, leaf.replace('.locals 6', '.locals 7') + '''

    iget-object v6, p0, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;''')
        leaf_result = '''    :goto_0
    if-eqz p0, :cond_3

    const-string p3, "isPureColor"'''
        edit(interceptor, leaf_result, '''    :goto_0
    invoke-static {v6, p1, p0}, Lcom/taplus/inject/PickedMedia;->attachmentResult(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;)Landroid/os/Bundle;
    move-result-object p0

    if-eqz p0, :cond_3

    const-string p3, "isPureColor"''')
    if not (aurora or rodin):
        hit = '''    :goto_1
    if-eqz v0, :cond_7

    const-string v1, "isPureColor"'''
        edit(interceptor, hit, '''    :goto_1
    iget-object v1, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v1, p1, v0}, Lcom/taplus/inject/PickedMedia;->attachmentResult(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;)Landroid/os/Bundle;
    move-result-object v0

    if-eqz v0, :cond_7

    const-string v1, "isPureColor"''')
        pure = f'''    iget-object v2, v7, Lcom/miui/contentcatcher/Interceptor;->e:{submitter}

    invoke-virtual {{v2, v1}}, {submitter}->f(Landroid/os/Bundle;)V

    iget-object v1, v7, Lcom/miui/contentcatcher/Interceptor;->c:Lmiui/contentcatcher/sdk/Token;'''
        edit(interceptor, pure, pure.replace('    invoke-virtual', '''    iget-object v3, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v3, p1, v0, v1, v7}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Landroid/os/Bundle;Ljava/lang/Object;)V

    invoke-virtual''', 1))
    web_view = 's' if shennong else 'r' if aurora else 'q' if rodin else 'p'
    web_bitmap = f'''    :cond_d
    const-string v1, "view_rect"

    iget-object v2, v7, Lcom/miui/contentcatcher/Interceptor;->{web_view}:Landroid/view/View;'''
    edit(interceptor, web_bitmap, web_bitmap.replace('    const-string', f'''    iget-object v1, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    iget-object v2, v7, Lcom/miui/contentcatcher/Interceptor;->{web_view}:Landroid/view/View;
    invoke-static {{v1, v2, v0, v7}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V

    const-string''', 1))
    web_parent = 'Lq0/b;' if shennong else 'Lr/b;'
    web = '''    :cond_8
    const-string v7, "catchType"

    invoke-virtual {v11, v7, v4}, Landroid/os/Bundle;->putInt(Ljava/lang/String;I)V'''
    edit(base / 'interceptor/catcher/WebViewCatcher.smali', web, web.replace('    const-string', f'''    iget-object v8, p0, {web_parent}->h:Landroid/app/Activity;
    invoke-static {{v8, p1, v11}}, Lcom/taplus/inject/PickedMedia;->fromSource(Landroid/app/Activity;Ljava/lang/String;Landroid/os/Bundle;)V

    const-string''', 1))


def patch_rubens(root, base, interceptor):
    # Android 14 OS2 has different obfuscated call sites and uses the original MotionEvent.
    edit(root / 'h1/g.smali', '''    const-string v4, "com.miui.catcherpatch.ViewContentFetcher"

    const/4 v5, 0x1

    .line 10
    invoke-virtual {v3}, Landroid/content/Context;->getClassLoader()Ljava/lang/ClassLoader;

    move-result-object v3

    .line 11
    invoke-static {v4, v5, v3}, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;

    move-result-object v3''', '''    const-class v3, Lcom/miui/catcherpatch/ViewContentFetcher;''')
    patch_original_dispatch(interceptor, 'Lu1/a;',
        '    invoke-virtual {v0, p1, p2}, Lu1/a;->c(Landroid/view/MotionEvent;Landroid/view/View;)V')
    listener = root / 'u1/a.smali'
    edit(listener, '# instance fields', '# instance fields\n.field public taplusHoldPending:Z')
    reset = '''.method public final a()V
    .locals 4

    const/4 v0, 0x0'''
    edit(listener, reset, reset + '\n    iput-boolean v0, p0, Lu1/a;->taplusHoldPending:Z')
    double_hold = '''    .line 19
    iget-object p1, p0, Lu1/a;->k:Landroid/graphics/PointF;'''
    edit(listener, double_hold, '''    const/4 v0, 0x1
    iput-boolean v0, p0, Lu1/a;->taplusHoldPending:Z

''' + double_hold)
    edit(listener, '''    iget p0, p0, Lu1/a;->e:I

    int-to-long v1, p0''', '''    iget v1, p0, Lu1/a;->e:I
    iget-boolean v2, p0, Lu1/a;->taplusHoldPending:Z
    if-eqz v2, :taplus_post_hold
    iget-object v2, p0, Lu1/a;->o:Landroid/app/Activity;
    invoke-static {v2, v1}, Lcom/taplus/inject/ClientHealth;->stationaryHoldDelay(Landroid/app/Activity;I)I
    move-result v1
    :taplus_post_hold
    int-to-long v1, v1''')
    capture = '    invoke-virtual {v1, p1, v3, v2}, Lcom/miui/contentcatcher/Interceptor;->n(Landroid/graphics/PointF;Landroid/graphics/PointF;Landroid/view/View;)Z'
    edit(root / 'u1/a$a.smali', capture, '''    iget-boolean v3, p0, Lu1/a;->taplusHoldPending:Z
    if-eqz v3, :taplus_capture
    iget-object v3, p0, Lu1/a;->o:Landroid/app/Activity;
    invoke-static {v3}, Lcom/taplus/inject/ClientHealth;->acceptAppHold(Landroid/app/Activity;)V
    :taplus_capture
    invoke-static {}, Lcom/taplus/inject/PickedMedia;->longPress()V
    iget-object v3, p0, Lu1/a;->m:Landroid/graphics/PointF;
''' + capture)
    leaf = '''.method public final a(Landroid/view/View;Ljava/util/ArrayList;I)V
    .locals 10'''
    edit(interceptor, leaf, leaf.replace('.locals 10', '.locals 11'))
    edit(interceptor, '''    const-string v0, "Interceptor_Catcher"

    if-nez p1, :cond_0

    const-string p0, "view is null"''', '''    iget-object v10, p0, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;

    const-string v0, "Interceptor_Catcher"

    if-nez p1, :cond_0

    const-string p0, "view is null"''')
    leaf_result = '''    :goto_0
    if-eqz v2, :cond_3

    const-string p0, "isPureColor"'''
    edit(interceptor, leaf_result, leaf_result.replace('    if-eqz', '''    invoke-static {v10, p1, v2}, Lcom/taplus/inject/PickedMedia;->attachmentResult(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;)Landroid/os/Bundle;
    move-result-object v2

    if-eqz''', 1))
    hit = '''    :goto_1
    if-eqz v1, :cond_7

    const-string v0, "isPureColor"'''
    edit(interceptor, hit, hit.replace('    if-eqz', '''    iget-object v0, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v0, p1, v1}, Lcom/taplus/inject/PickedMedia;->attachmentResult(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;)Landroid/os/Bundle;
    move-result-object v1

    if-eqz''', 1))
    pure = '    invoke-virtual {v2, v0}, Landroidx/lifecycle/l;->i(Landroid/os/Bundle;)V'
    edit(interceptor, pure, '''    iget-object v5, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v5, p1, v1, v0, v7}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Landroid/os/Bundle;Ljava/lang/Object;)V
''' + pure)
    selected = '    invoke-virtual {v0, v1}, Landroidx/lifecycle/l;->i(Landroid/os/Bundle;)V'
    edit(interceptor, selected, '''    iget-object v4, v3, Lcom/miui/contentcatcher/Interceptor$e;->a:Landroid/view/View;
    iget-object v5, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    invoke-static {v5, v4, v1, v7}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V
''' + selected)
    web_bitmap = '''    :cond_c
    const-string v1, "view_rect"'''
    edit(interceptor, web_bitmap, '''    :cond_c
    iget-object v1, v7, Lcom/miui/contentcatcher/Interceptor;->a:Landroid/app/Activity;
    iget-object v2, v7, Lcom/miui/contentcatcher/Interceptor;->s:Landroid/view/View;
    invoke-static {v1, v2, v0, v7}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V

    const-string v1, "view_rect"''')
    web = '''    :cond_8
    const-string v8, "catchType"'''
    edit(base / 'interceptor/catcher/WebViewCatcher.smali', web, '''    :cond_8
    iget-object v8, p0, Lp1/b;->h:Landroid/app/Activity;
    invoke-static {v8, p1, v7}, Lcom/taplus/inject/PickedMedia;->fromSource(Landroid/app/Activity;Ljava/lang/String;Landroid/os/Bundle;)V

    const-string v8, "catchType"''')


if __name__ == '__main__':
    patch(pathlib.Path(sys.argv[1]))
