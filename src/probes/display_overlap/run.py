"""Run against the staged development DLL on a D3D12 machine."""
import ctypes as c
from pathlib import Path

root = Path(__file__).resolve().parents[3]
dll = c.WinDLL(str(root / 'run/dxrmc/MCDR.dll'))
ptr, u64, i32 = c.c_void_p, c.c_uint64, c.c_int32


def bind(name, result, *arguments):
    function = getattr(dll, name if name.startswith('MCDR_') else 'mcdr_dx12' + name)
    function.argtypes = arguments
    function.restype = result
    return function


class Receipt(c.Structure):
    _fields_ = [('schema', i32), ('size', i32), ('serial', u64), ('identity', u64 * 4),
                ('provider', u64), ('history', u64), ('fence', u64), ('submit_queue', u64),
                ('present_queue', u64), ('submission', i32), ('outcome', i32), ('status', i32),
                ('flags', i32), ('outputs', i32), ('retirement', i32)]


note = c.create_string_buffer(1024)
assert bind('CreateDevice', i32, ptr, i32)(note, len(note)) > 0, note.value
window = bind('CreateHiddenWindow', u64, i32, i32)(64, 64)
assert window
surface = bind('CreateSurface', ptr, u64)(window)
assert surface and bind('ConfigureSurface', i32, ptr, i32, i32, i32)(surface, 64, 64, 0) == 1
ctx = bind('MCDR_D3D12_create_command_encoder', ptr)()
texture = bind('CreateTexture', ptr, *([i32] * 6))(47, 6, 64, 64, 1, 1)
assert ctx and texture
begin = bind('BeginCommandList', None, ptr)
submit = bind('Submit', u64, ptr)
present = bind('PresentSurface', None, ptr)
acquire = bind('AcquireSurface', i32, ptr)
blit = bind('BlitSurface', None, ptr, ptr, ptr)
independent = bind('BeginIndependentDisplayFrame', i32, ptr)
settle = bind('SettleDisplayFrameV1', i32, ptr, u64, c.POINTER(Receipt))
abort = bind('AbortDisplayFrame', i32, ptr)
async_begin = bind('AsyncRenderBeginFrame', i32, ptr)
async_ready = bind('AsyncSendCommandsReady', i32, ptr)
settle_command = bind('SettleCommandSubmissionV1', i32, ptr, u64, c.POINTER(u64))


def receipt(expected, timeout=0):
    value = Receipt(1, c.sizeof(Receipt))
    assert settle(ctx, timeout, c.byref(value)) == expected, (value.serial, value.outcome)
    return value


begin(ctx)
assert bind('BeginDisplayFrame', i32, ptr)(ctx) == 1
last_serial = 0
for _ in range(5):
    assert acquire(surface) == 1
    blit(ctx, surface, texture)
    fence = submit(ctx)
    assert fence > 0
    old = receipt(-1)
    assert old.serial > last_serial and old.fence == fence
    begin(ctx)
    assert independent(ctx) == 1
    assert receipt(-1).serial == old.serial
    present(surface)
    done = receipt(1)
    assert done.serial == old.serial and done.fence == fence and done.submission == 2
    assert done.outcome in (1, 2) and done.outputs == (1 if done.outcome == 1 else 0)
    assert receipt(-1).serial == old.serial + 1
    last_serial = old.serial
bind('InitAsyncRenderer', None, i32)(1)
assert async_begin(ctx) == 1
assert async_ready(ctx) == 1
fence = u64()
assert settle_command(ctx, 2000, c.byref(fence)) == 1
assert abort(ctx) == 1
done = receipt(1)
assert (done.serial, done.fence) == (last_serial + 1, fence.value)
assert (done.submission, done.outcome, done.outputs, done.flags) == (2, 5, 0, 0), (
    done.submission, done.outcome, done.outputs, done.flags)
print(f'Async without blit: SUBMITTED (fence {done.fence}), NOT_CALLED, zero output', flush=True)
last_serial = done.serial
begin(ctx)
assert bind('BeginDisplayFrame', i32, ptr)(ctx) == 1
for _ in range(5):
    assert acquire(surface) == 1
    blit(ctx, surface, texture)
    assert async_begin(ctx) == 1
    assert async_ready(ctx) == 1
    present(surface)
    fence = u64()
    assert settle_command(ctx, 2000, c.byref(fence)) == 1
    begin(ctx)
    assert independent(ctx) == 1
    done = receipt(1, 2000)
    assert done.serial == last_serial + 1 and done.fence == fence.value
    assert done.retirement == 1 and done.present_queue > done.submit_queue
    assert done.outcome in (1, 2) and done.outputs == (1 if done.outcome == 1 else 0)
    last_serial = done.serial
assert abort(ctx) == 1
assert receipt(1).outcome == 6
receipt(0)
assert bind('DestroyAsyncRenderer', i32)() == 1
bind('DestroyResource', None, ptr)(texture)
assert bind('DestroyCommandEncoderCheckedV1', i32, ptr)(ctx) == 1
assert bind('DestroySurfaceChecked', i32, ptr)(surface) == 1
bind('DestroyHiddenWindow', None, u64)(window)
assert bind('DestroyDeviceChecked', i32)() == 1
print('PASS synchronous and asynchronous overlap, skipped Present, ordered receipts, abort and shutdown')
