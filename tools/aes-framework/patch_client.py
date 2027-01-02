#!/usr/bin/env python3
"""Add media handling at the stock client's selected-result points."""
import pathlib
import re
import sys
from patch_factory import replace_once


def edit(path, before, after):
    path.write_text(replace_once(path.read_text(), before, after))


def add_health(interceptor, activity):
    text = interceptor.read_text()
    start = text.index('.method public constructor <init>(Landroid/app/Activity;)V\n')
    end = text.index('.end method', start)
    ctor = text[start:end]
    # The OEM constructor reuses both parameter registers later in its body.
    # Attach while p0/p1 still hold the interceptor and its Activity.
    anchor = f'    iput-object p1, p0, {activity}\n'
    patched = replace_once(ctor, anchor, anchor + '''
    invoke-static/range {p0 .. p1}, Lcom/taplus/inject/PickedMedia;->attachLayout(Ljava/lang/Object;Landroid/app/Activity;)V
''')
    interceptor.write_text(text[:start] + patched + text[end:])
    with interceptor.open('a') as output:
        output.write('''
.method public final taplusHealth(J)J
    .locals 2
    invoke-static {p0, p1, p2}, Lcom/taplus/inject/ClientHealth;->ping(Ljava/lang/Object;J)J
    move-result-wide v0
    return-wide v0
.end method
''')


def one(text, pattern, role):
    matches = list(re.finditer(pattern, text, re.MULTILINE))
    if len(matches) != 1:
        raise ValueError(f'Expected one AES {role}, found {len(matches)}')
    return matches[0]


def smali(root, descriptor):
    # Apktool disambiguates case collisions (e.g. I0/i0) with a .1 suffix.
    if not re.fullmatch(r'L[\w$]+(?:/[\w$]+)*;', descriptor):
        raise ValueError(f'Invalid AES class {descriptor}')
    name = descriptor[1:-1]
    for folder in (name, name.replace('/', '.1/', 1)):
        path = root / (folder + '.smali')
        if path.is_file() and path.read_text().partition('\n')[0].endswith(' ' + descriptor):
            return path
    raise ValueError(f'Missing AES class {descriptor}')


INTERCEPTOR = 'Lcom/miui/contentcatcher/Interceptor;'
PRESS = '(Landroid/graphics/PointF;Landroid/graphics/PointF;Landroid/view/View;)Z'


def patch_press_roots(text, expected):
    # Keep the event's root in place; validate its window instead of requiring the main decor.
    pattern = (r'(->getDecorView\(\)Landroid/view/View;\n\n    move-result-object (\w+)\n\n)'
               r'    if-ne (\w+), \2, (:cond_\w+)')
    patched, count = re.subn(pattern, r'\1    invoke-static {\2, \3}, Lcom/taplus/inject/PickedMedia;'
                             r'->isPressRoot(Landroid/view/View;Landroid/view/View;)Z\n'
                             r'    move-result \2\n    if-eqz \2, \4', text)
    if count != expected:
        raise ValueError(f'Expected {expected} AES press window checks, found {count}')
    return patched


def patch(root, suppress_app_hold=False):
    base = root / 'com/miui/contentcatcher'
    interceptor = base / 'Interceptor.smali'
    text = interceptor.read_text()
    activity = one(text, rf'^    iput-object p1, p0, ({INTERCEPTOR}->[\w$]+:Landroid/app/Activity;)$', 'activity store')[1]
    press = one(text, r'^\.method public final ([\w$]+)' + re.escape(PRESS) + r'\n    \.locals \d+\n', 'long press')
    leaf = one(text, r'^\.method public final [\w$]+\(Landroid/view/View;Ljava/util/ArrayList;I\)V\n'
               r'    \.locals (6|10)$(?=(?:(?!^\.end method)[\s\S])*?"isPureColor")', 'leaf fetcher')
    legacy = leaf[1] == '10'
    surface_client = 'photoSurfaceMarker' in text
    fetcher_type = one(text, r'^    invoke-static \{\}, (L[\w$/]+;)->[\w$]+\(\)Ljava/lang/Class;$', 'fetcher factory')[1]
    fetcher = smali(root, fetcher_type)
    # Resolve the fetcher in the module's loader, not the APK loader.
    if legacy:
        edit(fetcher, '''    const-string v4, "com.miui.catcherpatch.ViewContentFetcher"

    const/4 v5, 0x1

    .line 10
    invoke-virtual {v3}, Landroid/content/Context;->getClassLoader()Ljava/lang/ClassLoader;

    move-result-object v3

    .line 11
    invoke-static {v4, v5, v3}, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;

    move-result-object v3''', '''    const-class v3, Lcom/miui/catcherpatch/ViewContentFetcher;''')
    else:
        edit(fetcher, '''    const-string v5, "com.miui.catcherpatch.ViewContentFetcher"

    invoke-virtual {v1}, Landroid/content/Context;->getClassLoader()Ljava/lang/ClassLoader;

    move-result-object v1

    const/4 v6, 0x1

    invoke-static {v5, v6, v1}, Ljava/lang/Class;->forName(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;

    move-result-object v1''', '''    const-class v1, Lcom/miui/catcherpatch/ViewContentFetcher;''')

    dispatch = one(text, r'^\.method public final dispatchTouchEvent\(Landroid/view/MotionEvent;Landroid/view/View;Landroid/app/Activity;\)Z\n'
                   r'    \.locals (1|4)\n[\s\S]*?^\.end method', 'dispatch')
    body = dispatch[0]
    call = one(body, r'^    invoke-virtual \{(v[02]), (\w+, \w+)\}, (L[\w$/]+;)->([\w$]+)'
               r'(\(Landroid/view/(?:MotionEvent;Landroid/view/View|View;Landroid/view/MotionEvent);\)V)$', 'listener call')
    receiver, args, listener_type, method, signature = call.groups()
    original = dispatch[1] == '1'
    event = 'p1' if original else 'v1'
    expected = f'{event}, p2' if signature.startswith('(Landroid/view/MotionEvent;') else f'p2, {event}'
    if args != expected or receiver != ('v0' if original else 'v2'):
        raise ValueError('Unexpected AES event registers')
    listener = smali(root, listener_type)
    one(listener.read_text(), r'^\.method public final ' + re.escape(method + signature) + '$', 'listener method')
    load = one(body, rf'iget-object {receiver}, p0, {INTERCEPTOR}->[\w$]+:{re.escape(listener_type)}\n\n'
               rf'    if-eqz {receiver}, (:cond_\w+)', 'listener load')
    if suppress_app_hold:
        if original:
            body = replace_once(body, '.locals 1', '.locals 2')
            skip = one(body, r'^    (:cond_\w+)\n    const/4 p0, 0x0\n\n    return p0', 'dispatch exit')[1]
        else:
            skip = load[1]
        context = 'v1' if original else 'v3'
        body = replace_once(body, call[0], call[0] + f'''

    iget-boolean {receiver}, {receiver}, {listener_type}->taplusHoldPending:Z
    iget-object {context}, p0, {activity}
    invoke-static {{{context}, p1, p2, {receiver}}}, Lcom/taplus/inject/ClientHealth;->gateAppHold(Landroid/app/Activity;Landroid/view/MotionEvent;Landroid/view/View;Z)Z
    move-result {receiver}
    if-nez {receiver}, {skip}''')
    listener.write_text(patch_press_roots(listener.read_text(), 2))
    patch_hold(root, listener, listener_type, press[1], legacy, suppress_app_hold)
    end = text.index('.end method', press.end())
    text = text[:press.end()] + patch_press_roots(text[press.end():end], 1) + text[end:]
    # Per interceptor: 0 before the first event, 1 enabled, -1 disabled. Refresh on every DOWN.
    text = replace_once(text, '# instance fields', '# instance fields\n.field private taplusHoldState:I')
    start = body.index('\n', body.index('    .locals ')) + 1
    body = body[:start] + f'''
    if-eqz p1, :taplus_native_hold_enabled
    invoke-virtual {{p1}}, Landroid/view/MotionEvent;->getActionMasked()I
    move-result v0
    if-eqz v0, :taplus_read_hold
    iget v0, p0, {INTERCEPTOR}->taplusHoldState:I
    if-nez v0, :taplus_check_hold
    :taplus_read_hold
    iget-object v0, p0, {activity}
    invoke-static {{v0}}, Lcom/taplus/inject/PickedMedia;->nativeHoldEnabled(Landroid/content/Context;)Z
    move-result v0
    if-nez v0, :taplus_store_hold
    const/4 v0, -0x1
    :taplus_store_hold
    iput v0, p0, {INTERCEPTOR}->taplusHoldState:I
    :taplus_check_hold
    if-gtz v0, :taplus_native_hold_enabled
    const/4 v0, 0x0
    return v0
    :taplus_native_hold_enabled
''' + body[start:]
    text = replace_once(text, dispatch[0], body)
    if not legacy:
        gesture = '    move-object/from16 v8, p1\n\n    move-object/from16 v2, p3'
        text = replace_once(text, gesture, '    invoke-static {}, Lcom/taplus/inject/PickedMedia;->longPress()V\n' + gesture)
    interceptor.write_text(text)
    add_health(interceptor, activity)

    # Follow the selected Bundle into its submitter; reuse the paired View read.
    selected = one(text, rf'iget-object v0, v7, {INTERCEPTOR}->[\w$]+:(L[\w$/]+;)\s+(?:\.line \d+\s+)?'
                   r'iget-object v1, v3, (L[\w$/]+;)->[\w$]+:Landroid/os/Bundle;\s+(?:\.line \d+\s+)?'
                   r'(    invoke-virtual \{v0, v1\}, (\1->[\w$]+\(Landroid/os/Bundle;\)V))$', 'selected submission')
    submit = selected[4]
    # Only supplement an empty OEM result list, after WebView/SurfaceView dispatch.
    # Feed the pair back through the same EditText check and submitter as native hits.
    loop = one(text, r'^    invoke-virtual \{v0\}, Ljava/util/ArrayList;->size\(\)I\n\n'
               r'    move-result v1\n\n    (?:move v2, v10|const/4 v2, 0x0)\n\n    :goto_\w+\n'
               r'    if-ge v2, v1, :cond_\w+\n\n(?:    \.line \d+\n)?'
               r'    invoke-virtual \{v0, v2\}, Ljava/util/ArrayList;->get\(I\)Ljava/lang/Object;\n\n'
               rf'    move-result-object v3\n\n    check-cast v3, {re.escape(selected[2])}$', 'pick results')[0]
    edit(interceptor, loop, f"""    invoke-virtual {{v0}}, Ljava/util/ArrayList;->isEmpty()Z
    move-result v1
    if-eqz v1, :taplus_results
    iget-object v1, v7, {activity}
    move-object/from16 v2, p3
    move-object/from16 v3, p1
    move-object/from16 v4, p2
    invoke-static {{v1, v2, v3, v4}}, Lcom/taplus/inject/PressSelection;->fallback(Landroid/app/Activity;Landroid/view/View;Landroid/graphics/PointF;Landroid/graphics/PointF;)Landroid/util/Pair;
    move-result-object v1
    if-eqz v1, :taplus_results
    iget-object v2, v1, Landroid/util/Pair;->first:Ljava/lang/Object;
    check-cast v2, Landroid/view/View;
    iget-object v3, v1, Landroid/util/Pair;->second:Ljava/lang/Object;
    check-cast v3, Landroid/os/Bundle;
    new-instance v1, {selected[2]}
    invoke-direct {{v1, v2, v3}}, {selected[2]}-><init>(Landroid/view/View;Landroid/os/Bundle;)V
    invoke-virtual {{v0, v1}}, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z
    :taplus_results
""" + loop)
    view = one(text, rf'^    iget-object v4, v3, {re.escape(selected[2])}->[\w$]+:Landroid/view/View;$', 'selected view')[0]
    edit(interceptor, selected[3], view + f'''
    iget-object v5, v7, {activity}
    invoke-static {{v5, v4, v1, v7}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V
''' + selected[3])
    web_bitmap = one(text, r'^    const-string v1, "view_rect"\n\n(?:    \.line \d+\n)?'
                     rf'    iget-object v2, v7, ({INTERCEPTOR}->[\w$]+:Landroid/view/View;)$', 'web view')
    edit(interceptor, web_bitmap[0], f'''    iget-object v1, v7, {activity}
    iget-object v2, v7, {web_bitmap[1]}
    invoke-static {{v1, v2, v0, v7}}, Lcom/taplus/inject/PickedMedia;->fromWebPreview(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V

''' + web_bitmap[0])
    web = base / 'interceptor/catcher/WebViewCatcher.smali'
    source = web.read_text()
    parent = one(source, r'^\.super (L[\w$/]+;)$', 'WebViewCatcher parent')[1]
    web_activity = one(smali(root, parent).read_text(), r'^\.field (?:\w+ )+([\w$]+:Landroid/app/Activity;)$', 'web activity')[1]
    bundle = 'v7' if legacy else 'v11'
    key = 'v8' if legacy else 'v7'
    anchor = one(source, rf'^    const-string {key}, "catchType"\n\n(?:    \.line \d+\n)?'
                 rf'    invoke-virtual \{{{bundle}, {key}, v\d+\}}, Landroid/os/Bundle;->putInt\(Ljava/lang/String;I\)V$', 'web result')[0]
    edit(web, anchor, f'''    iget-object v8, p0, {parent}->{web_activity}
    invoke-static {{v8, p1, {bundle}}}, Lcom/taplus/inject/PickedMedia;->fromSource(Landroid/app/Activity;Ljava/lang/String;Landroid/os/Bundle;)V

''' + anchor)
    if surface_client:
        patch_surface_results(root, interceptor, activity, submit)
    elif legacy or 'const-string v14, "isPureColor"' not in text:
        # Pair the OEM pure-colour screenshot with its original result.
        ctx, result, screenshot = ('v5', 'v1', 'v0') if legacy else ('v3', 'v0', 'v1')
        pure = f'    invoke-virtual {{v2, {screenshot}}}, {submit}'
        edit(interceptor, pure, f"""    iget-object {ctx}, v7, {activity}
    invoke-static {{{ctx}, p1, {result}, {screenshot}, v7}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Landroid/os/Bundle;Ljava/lang/Object;)V
""" + pure)


def patch_hold(root, listener, kind, press, legacy, suppress):
    text = listener.read_text()
    owner = re.escape(kind)
    handler_type = one(text, rf'invoke-direct \{{\w+, p0\}}, (L[\w$/]+;)-><init>\({owner}\)V', 'gesture handler')[1]
    handler = smali(root, handler_type)
    capture = f'    invoke-virtual {{v1, p1, v3, v2}}, {INTERCEPTOR}->{press}{PRESS}'
    callback = handler.read_text()
    if callback.count(capture) != 1:
        raise ValueError('Expected one AES gesture callback')
    if legacy:
        edit(handler, capture, '    invoke-static {}, Lcom/taplus/inject/PickedMedia;->longPress()V\n' + capture)
    if not suppress:
        return
    activity = one(text, rf'iput-object p3, p0, ({owner}->[\w$]+:Landroid/app/Activity;)', 'listener activity')[1]
    reset = one(text, r'^\.method public final [\w$]+\(\)V\n    \.locals [46]\n\n    const/4 v0, 0x0', 'listener reset')[0]
    edit(listener, '# instance fields', '# instance fields\n.field public taplusHoldPending:Z')
    edit(listener, reset, reset + f'\n    iput-boolean v0, p0, {kind}->taplusHoldPending:Z')
    if legacy:
        double = one(text, rf'^    \.line 19\n    iget-object p1, p0, {owner}->[\w$]+:Landroid/graphics/PointF;', 'two-finger hold')[0]
        edit(listener, double, f'''    const/4 v0, 0x1
    iput-boolean v0, p0, {kind}->taplusHoldPending:Z

''' + double)
        delay = one(text, rf'    iget p0, p0, ({owner}->[\w$]+:I)\n\n    int-to-long v1, p0', 'hold delay')
        edit(listener, delay[0], f'''    iget v1, p0, {delay[1]}
    iget-boolean v2, p0, {kind}->taplusHoldPending:Z
    if-eqz v2, :taplus_post_hold
    iget-object v2, p0, {activity}
    invoke-static {{v2, v1}}, Lcom/taplus/inject/ClientHealth;->stationaryHoldDelay(Landroid/app/Activity;I)I
    move-result v1
    :taplus_post_hold
    int-to-long v1, v1''')
    else:
        # Only the two-finger branch stores v2. The single-finger branch stores v1.
        view = one(callback, rf'iget-object v2, p0, ({owner}->[\w$]+:Landroid/view/View;)', 'hold view')[1]
        store = f'    iput-object v2, v0, {view}\n\n    invoke-static {{}}, Landroid/os/Message;->obtain()Landroid/os/Message;'
        block = one(text, re.escape(store) + r'(?:(?!\n    :)[\s\S])*?'
                    r'invoke-virtual [^\n]+->sendMessageDelayed\(Landroid/os/Message;J\)Z', 'two-finger timer')[0]
        patched = block.replace('\n\n', f'\n    const/4 v3, 0x1\n    iput-boolean v3, v0, {kind}->taplusHoldPending:Z\n\n', 1)
        if 'int-to-long v3, v1' in block:
            # Newer clients load the delay after creating the message.
            anchor = '    int-to-long v3, v1'
            patched = replace_once(patched, anchor, f'''    iget-object v3, v0, {activity}
    invoke-static {{v3, v1}}, Lcom/taplus/inject/ClientHealth;->stationaryHoldDelay(Landroid/app/Activity;I)I
    move-result v1
''' + anchor)
        else:
            if f'iget-object v8, v0, {activity}' not in text or 'int-to-long v1, v5' not in block:
                raise ValueError('Unsupported AES timer registers')
            patched = replace_once(patched, '    int-to-long v1, v5', '''    invoke-static {v8, v5}, Lcom/taplus/inject/ClientHealth;->stationaryHoldDelay(Landroid/app/Activity;I)I
    move-result v5
    int-to-long v1, v5''')
        edit(listener, block, patched)
    point = one(callback, rf'^    iget-object v3, p0, {owner}->[\w$]+:Landroid/graphics/PointF;$', 'hold point')[0]
    edit(handler, point, f'''    iget-boolean v3, p0, {kind}->taplusHoldPending:Z
    if-eqz v3, :taplus_capture
    iget-object v3, p0, {activity}
    invoke-static {{v3}}, Lcom/taplus/inject/ClientHealth;->acceptAppHold(Landroid/app/Activity;)V
    :taplus_capture
''' + point)


def patch_surface_results(root, interceptor, activity, submit):
    # AES 5.2.1 keeps the selected result, screenshot and async PixelCopy paths separate.
    # Give the pure-colour screenshot the same pick ID as its selected View result.
    signature = '(Landroid/graphics/PointF;Landroid/graphics/PointF;Ljava/util/HashMap;)V'
    extended = signature.replace(')V', 'Landroid/view/View;Landroid/os/Bundle;)V')
    text = interceptor.read_text()
    screenshot = one(text, r'^\.method public final ([\w$]+)' + re.escape(signature) + r'\n[\s\S]*?^\.end method', 'screenshot submission')
    wrapper = screenshot[0].replace(' ' + screenshot[1] + signature, ' taplusScreenshot' + extended, 1)
    anchor = '    invoke-virtual {p1, v0}, ' + submit
    wrapper = replace_once(wrapper, anchor, f'''    iget-object v1, p0, {activity}
    invoke-static {{v1, p4, p5, v0, p0}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Landroid/os/Bundle;Ljava/lang/Object;)V

''' + anchor)
    interceptor.write_text(text + '\n\n' + wrapper + '\n')
    edit(interceptor, '    invoke-virtual {v7, v1, v2, v3}, Lcom/miui/contentcatcher/Interceptor;->' + screenshot[1] + signature,
         '''    move-object v6, v0
    move-object v5, v8
    move-object v4, v3
    move-object v3, v2
    move-object v2, v1
    move-object v1, v7
    invoke-virtual/range {v1 .. v6}, Lcom/miui/contentcatcher/Interceptor;->taplusScreenshot''' + extended)

    # Keep the exact SurfaceView weakly until the OEM's validated PixelCopy result arrives.
    capture = one(text, r'^    invoke-direct/range \{v15 \.\. v20\}, (L[\w$/]+;)-><init>\(Landroid/view/Surface;IILandroid/graphics/Rect;Ljava/lang/String;\)V$', 'surface candidate')
    candidate = capture[1]
    callback, bridge = one(text, r'invoke-direct/range \{v1 \.\. v8\}, (L[\w$/]+;)-><init>\(L[\w$/]+;I'
                           r'Ljava/util/ArrayList;Landroid/graphics/PointF;Landroid/graphics/PointF;Landroid/os/Handler;(L[\w$/]+;)\)V', 'surface callback').groups()
    edit(smali(root, candidate), '# instance fields', '# instance fields\n.field public taplusView:Ljava/lang/ref/WeakReference;')
    edit(interceptor, capture[0], capture[0] + f'''

    new-instance v7, Ljava/lang/ref/WeakReference;
    invoke-direct {{v7, v2}}, Ljava/lang/ref/WeakReference;-><init>(Ljava/lang/Object;)V
    iput-object v7, v3, {candidate}->taplusView:Ljava/lang/ref/WeakReference;''')
    path = smali(root, callback)
    body = path.read_text()
    result = one(body, rf'^    iget-object p1, p1, {re.escape(candidate)}->[\w$]+:Landroid/graphics/Rect;$', 'surface rect')[0]
    link = one(body, rf'iget-object p0, p0, ({re.escape(callback)}->[\w$]+:{re.escape(bridge)})', 'surface bridge')[1]
    target = one(smali(root, bridge).read_text(), rf'iput-object p1, p0, ({re.escape(bridge)}->[\w$]+:{INTERCEPTOR})', 'surface interceptor')[1]
    edit(path, result, f'''    iget-object v6, p1, {candidate}->taplusView:Ljava/lang/ref/WeakReference;
    if-eqz v6, :taplus_surface_result
    invoke-virtual {{v6}}, Ljava/lang/ref/Reference;->get()Ljava/lang/Object;
    move-result-object v6
    check-cast v6, Landroid/view/View;
    iget-object v7, p0, {link}
    iget-object v7, v7, {target}
    iget-object v8, v7, {activity}
    invoke-static {{v8, v6, v3, v7}}, Lcom/taplus/inject/PickedMedia;->fromView(Landroid/app/Activity;Landroid/view/View;Landroid/os/Bundle;Ljava/lang/Object;)V
    :taplus_surface_result
''' + result)


if __name__ == '__main__':
    try:
        suppress_app_hold = len(sys.argv) > 2 and sys.argv[2].lower() == 'true'
        patch(pathlib.Path(sys.argv[1]), suppress_app_hold)
    except (ValueError, FileNotFoundError) as error:
        print('Unsupported AES: ' + str(error), file=sys.stderr)
        raise SystemExit(21)
