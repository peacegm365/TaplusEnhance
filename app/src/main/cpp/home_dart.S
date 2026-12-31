#include "home_targets.h"

.text
// Both sidebar paths compare elapsed milliseconds with 49 and branch on LS.
// Resume at the original spill and branch with elapsed + 1 <= configured ms.
.hidden taplus_side_delay_ms
.hidden taplus_sidebar_resume
.macro sidebar_delay name, offset
.global \name
.hidden \name
.type \name, %function
\name:
    mov w8, #1000
    mov w9, #0xde83
    mul x8, x0, x8
    movk w9, #0x431b, lsl #16
    umull x9, w1, w9
    add x8, x8, x9, lsr #50
    adrp x16, taplus_side_delay_ms
    ldr w16, [x16, :lo12:taplus_side_delay_ms]
    add x17, x8, #1
    cmp x17, x16
    adrp x17, taplus_sidebar_resume
    add x17, x17, :lo12:taplus_sidebar_resume
    ldr x17, [x17, #\offset]
    br x17
.size \name, .-\name
.endm
sidebar_delay taplus_sidebar_move, 0
sidebar_delay taplus_sidebar_idle, 8

// Action strings have the same OneByteString layout as the original pool literal.
.p2align 2
.global taplus_function_key
.hidden taplus_function_key
.hidden taplus_voice_pool_offset
.type taplus_function_key, %function
taplus_function_key:
    stp x9, x10, [x15, #-64]!
    stp x11, x12, [x15, #16]
    stp x16, x17, [x15, #32]
    mrs x9, nzcv
    str x9, [x15, #48]
    tbz x1, #0, 9f
    adrp x16, taplus_voice_pool_offset
    ldr w16, [x16, :lo12:taplus_voice_pool_offset]
    ldr x16, [x27, x16]
    ldur w9, [x1, #-1]
    ldur w10, [x16, #-1]
    ubfx w9, w9, #12, #20
    ubfx w10, w10, #12, #20
    cmp w9, w10
    b.ne 9f
    ldur w9, [x1, #7]
    cmp w9, #24
    b.eq 1f
    cmp w9, #32
    b.ne 9f
    ldur x9, [x1, #15]
    movz x10, #0x6154
    movk x10, #0x6c70, lsl #16
    movk x10, #0x7375, lsl #32
    movk x10, #0x6e49, lsl #48
    cmp x9, x10
    b.ne 9f
    ldur x9, [x1, #23]
    movz x10, #0x6574
    movk x10, #0x746e, lsl #16
    movk x10, #0x6142, lsl #32
    movk x10, #0x6c6c, lsl #48
    cmp x9, x10
    b.eq 2f
    b 9f
1:
    ldur x9, [x1, #15]
    movz x10, #0x6154
    movk x10, #0x6c70, lsl #16
    movk x10, #0x7375, lsl #32
    movk x10, #0x6f50, lsl #48 // TaplusPo
    cmp x9, x10
    b.eq 3f
    movk x10, #0x614d, lsl #48 // TaplusMa
    cmp x9, x10
    b.ne 9f
    ldur w9, [x1, #23]
    movz w10, #0x756e
    b 4f
3:
    ldur w9, [x1, #23]
    movz w10, #0x7472
4:
    movk w10, #0x6c61, lsl #16
    cmp w9, w10
    b.ne 9f
2:
    mov x1, x16
9:
    ldr x9, [x15, #48]
    msr nzcv, x9
    ldp x16, x17, [x15, #32]
    ldp x11, x12, [x15, #16]
    ldp x9, x10, [x15], #64
    adrp x16, :got:taplus_original_function_key
    ldr x16, [x16, :got_lo12:taplus_original_function_key]
    ldr x16, [x16]
    br x16
.size taplus_function_key, .-taplus_function_key
// The six entry points below run inside existing Dart frames. Do not put a
// native return address on the Dart stack at a GC safepoint.
.hidden taplus_delay_targets
.hidden taplus_delay_row
.hidden taplus_delay_key
.hidden taplus_delay_save
.macro delay_target dst, index
    adrp x9, taplus_delay_targets
    add x9, x9, :lo12:taplus_delay_targets
    ldr \dst, [x9, #(8 * \index)]
.endm

// Dart keeps the hardware SP near the stack limit. Give native leaves an
// aligned stack below x15 and restore both pointers before resuming AOT code.
.macro delay_leaf fn
    mov x10, sp
    sub x11, x15, #16
    and x11, x11, #-16
    mov sp, x11
    stp x10, x15, [sp]
    bl \fn
    ldp x10, x15, [sp]
    mov sp, x10
.endm

.macro delay_list name, site
.global \name
.hidden \name
.type \name, %function
\name:
    ldur x1, [x29, #-8]
    cmp w1, w22
    b.eq 1f
    add x0, x26, #96
    mov x2, x22
    delay_leaf taplus_delay_row
    cbz x0, 1f
    // Reuse the original list type check, growth and write barrier.
    delay_target x17, \site
    sub x17, x17, #DELAY_LIST_BACK
    br x17
1:
    ldur x0, [x29, #-16]
    mov x15, x29
    ldp x29, x30, [x15], #16
    ret
.size \name, .-\name
.endm
delay_list taplus_nav_delay_list,  DELAY_NAV_LIST
delay_list taplus_full_delay_list, DELAY_FULL_LIST

// The normal side builder captures five variables. The extra two on our Obx
// hold the option pairs and current index. RxMap.[] has already run here.
.macro delay_popup name, site
.global \name
.hidden \name
.type \name, %function
\name:
    ldur x1, [x29, #-8]
    ldur w2, [x1, #7]
    cmp w2, #7
    b.ne 2f
    ldur w2, [x0, #-1]
    ubfx w2, w2, #12, #20
    cmp w2, #0x56                    // _Map from Map.fromLiteral
    b.eq 1f
    mov x3, x0
    ldur x2, [x29, #-24]
    add x0, x26, #96
    delay_leaf taplus_delay_key
    cbz x0, 3f
    // Keep the key in a live tagged spill. This call uses the same stack map
    // as the preceding interpolation, with one extra tagged outgoing argument.
    stur x0, [x29, #-24]
    ldur x1, [x29, #-8]
    ldur w2, [x1, #35]
    add x2, x2, x28, lsl #32
    delay_target x3, DELAY_MAP_POOL
    ldr x3, [x27, x3]
    sub x15, x15, #8
    stp x2, x3, [x15]
    delay_target x30, \site
    delay_target x17, DELAY_MAP_FACTORY
    br x17
1:
    add x15, x15, #8
    mov x4, x0
    ldur x3, [x29, #-24]
    ldur w5, [x1, #35]
    add x5, x5, x28, lsl #32
    ldur w6, [x1, #39]
    add x5, x5, x6, lsl #2
    ldur w5, [x5, #15]
    add x5, x5, x28, lsl #32
    stur x5, [x29, #-24]
    b 4f
2:
    mov x3, x0
    ldur w4, [x1, #23]
    add x4, x4, x28, lsl #32
4:
    mov x0, x1
    stur x3, [x29, #-48]
    // The key and options use x3/x4 on 8.01.02 and x1/x2 on 8.01.03.
    // Both builders reload them from the same two frame slots.
    stur x4, [x29, #-40]
    mov x1, x3
    mov x2, x4
    delay_target x17, \site
    add x17, x17, #24
    br x17
3:
    delay_target x17, DELAY_EMPTY_POOL
    ldr x0, [x27, x17]              // host's empty widget
    mov x15, x29
    ldp x29, x30, [x15], #16
    ret
.size \name, .-\name
.endm
delay_popup taplus_nav_delay_popup,  DELAY_NAV_POPUP
delay_popup taplus_full_delay_popup, DELAY_FULL_POPUP

.macro delay_select name, site, controller
.global \name
.hidden \name
.type \name, %function
\name:
    ldur x1, [x29, #-16]
    ldur w1, [x1, #11]
    add x1, x1, x28, lsl #32
    ldur w2, [x1, #7]
    cmp w2, #7
    b.ne 1f
    ldur x0, [x29, #-24]
    delay_leaf taplus_delay_save
    cbz w0, 2f
    // Refresh the same observable without writing a gesture. Return through
    // the normal Future<bool> completion with the provider's result.
    ldur x1, [x29, #-16]
    ldur w1, [x1, #11]
    add x1, x1, x28, lsl #32
    ldur w1, [x1, #15]
    add x1, x1, x28, lsl #32
    ldur w1, [x1, #\controller]
    add x1, x1, x28, lsl #32
    ldur w1, [x1, #35]
    add x1, x1, x28, lsl #32
    delay_target x30, \site
    add x30, x30, #DELAY_ACCEPTED
    delay_target x17, DELAY_REFRESH
    br x17
2:
    delay_target x17, \site
    add x17, x17, #DELAY_REJECTED
    br x17
1:
    ldur x3, [x29, #-32]
    ldur x0, [x3, #-1]
    ubfx x0, x0, #12, #20
    delay_target x16, DELAY_ACTION_POOL
    ldr x16, [x27, x16]
    delay_target x17, \site
    add x17, x17, #20
    br x17
.size \name, .-\name
.endm
delay_select taplus_nav_delay_select,  DELAY_NAV_SELECT, 23
delay_select taplus_full_delay_select, DELAY_FULL_SELECT, 27
.section .note.GNU-stack,"",%progbits
