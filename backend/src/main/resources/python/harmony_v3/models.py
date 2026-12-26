from demucs.apply import apply_model
import hashlib
import importlib.metadata as meta
from pathlib import Path
import sys
import types

import numpy as np

import torch
import yaml

RATE, WINDOW, CROSS = 44100, 352800, 22050
WEIGHT = '1de20d459332fe8869aeb01327a31df0032262706e1365114e852dc271779813'
CONFIG = 'b35077d94861f068097cce1a5e54633c055e7dcc2613eade4e4dc7c7c9c3f48b'


def digest(path):
    with open(path, 'rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def load_model(directory):
    checkpoint = directory / 'mel.ckpt.verified'
    config = directory / 'mel.yaml'
    if digest(config) != CONFIG or digest(checkpoint) != WEIGHT:
        raise ValueError('权重或配置校验失败')
    if meta.version('rotary-embedding-torch') != '0.6.5' or meta.version('audio-separator') != '0.49.2':
        raise ValueError('模型依赖版本不符')
    # 仅在专用进程内导入网络结构，禁止初始化在线下载器。
    package = types.ModuleType('audio_separator.separator')
    package.__path__ = [str(meta.distribution('audio-separator').locate_file('audio_separator/separator'))]
    sys.modules.setdefault(package.__name__, package)
    from audio_separator.separator.uvr_lib_v5.roformer.mel_band_roformer import MelBandRoformer
    kw = yaml.safe_load(config.read_text().replace('!!python/tuple', ''))['model']
    for name in ('freqs_per_bands', 'multi_stft_resolutions_window_sizes'):
        if name in kw:
            kw[name] = tuple(kw[name])
    import inspect
    if 'use_torch_checkpoint' in inspect.signature(MelBandRoformer).parameters:
        kw['use_torch_checkpoint'] = False
    state = torch.load(checkpoint, map_location='cpu', weights_only=True, mmap=True)
    network = MelBandRoformer(**kw)
    network.load_state_dict(state.get('state_dict', state), strict=True, assign=True)
    return network.eval()


@torch.inference_mode()
def separate(pcm, network):
    # 只分配一个带上下文的分析窗。交叉区的乘加及两次相减与盲听参考一致。
    x = torch.from_numpy(np.ascontiguousarray(pcm.T))
    out = torch.zeros_like(x)
    block = torch.zeros((2, WINDOW))
    w = torch.ones(WINDOW)
    w[:CROSS] = torch.linspace(0, 1, CROSS)
    w[-CROSS:] = 1 - w[:CROSS]
    for pos in range(0, len(pcm), WINDOW - CROSS):
        start = pos - CROSS // 2
        lo, hi = max(0, start), min(len(pcm), start + WINDOW)
        valid = slice(lo - start, hi - start)
        block.zero_()
        block[:, valid] = x[:, lo:hi]
        lead = network(block[None]).reshape(2, -1)[:, :WINDOW]
        if lead.shape != block.shape or not torch.isfinite(lead).all():
            raise ValueError('无效分轨')
        # 首尾没有相邻窗口补足权重，单独校正，避免残差减法漏回原伴奏。
        weights = w[valid].clone()
        if pos == 0:
            weights[:CROSS // 2] = 1
        if pos + WINDOW - CROSS >= len(pcm):
            weights[max(0, start + WINDOW - CROSS - lo):] = 1
        out[:, lo:hi] += (block[:, valid] - lead[:, valid]) * weights
    return (x - out).T.contiguous().numpy()



AUX_WINDOW = 343980
AUX_CROSS = 44100

def predict(model, data):
    if not np.any(data):
        return np.zeros_like(data)
    device = next(model.parameters()).device
    x = torch.from_numpy(data.T.copy())
    mono = x.mean(0)
    shift = mono.mean()
    scale = mono.std(unbiased=False)
    if scale < 1e-7:
        scale = x.square().mean().sqrt().clamp(min=1e-7)
    with torch.inference_mode():
        out = apply_model(model, ((x-shift)/scale)[None], device=device, shifts=0,
                          split=False, progress=False)[0, model.sources.index('vocals')]
        return (out * scale + shift).cpu().numpy().T.copy()

def blocks(x, infer, ready, seek=0, window=AUX_WINDOW, cross=AUX_CROSS):
    """每块只依赖自己和上一块；支持从播放点所在的块开始。"""
    if not 0 < 2*cross < window or not 0 <= seek < len(x):
        raise ValueError('窗口或定位非法')
    step = window - cross
    fade = np.sin(np.linspace(0, np.pi/2, cross, dtype=np.float64))[:, None]**2
    starts = list(range(0, max(1, len(x)-cross), step))
    pivot = min(seek // step, len(starts)-1)
    order = list(range(pivot, len(starts))) + list(range(pivot))
    if pivot:
        order.insert(1, order.pop())
    tails, heads = {}, {}
    out = np.empty_like(x)
    for i in order:
        a = starts[i]
        part = x[a:a+window]
        z = infer(np.pad(part, ((0,window-len(part)),(0,0))))[:len(part)]
        if z.shape != part.shape or not np.isfinite(z).all():
            raise ValueError('模型返回非法波形')
        if i:
            heads[i] = z[:cross].copy()
        if i+1 < len(starts):
            tails[i+1] = z[-cross:].copy()
        left = cross if i else 0
        right = step if i+1 < len(starts) else len(z)
        out[a+left:a+right] = z[left:right]
        for k in (i,i+1):
            if k in heads and k in tails:
                b = starts[k]
                out[b:b+cross] = tails.pop(k)*(1-fade) + heads.pop(k)*fade
                if k == i: left = 0
                else: right += cross
        if right > left:
            ready(a+left, out[a+left:a+right])
    assert not heads and not tails
    return out

def selective(x,v,predict):
    if x.shape!=v.shape or not np.isfinite(v).all():
        raise ValueError('主唱轨异常')
    starts=iter(range(0,max(1,len(x)-AUX_CROSS),AUX_WINDOW-AUX_CROSS))
    stats=[0,0]
    def infer(block):
        a=next(starts)
        context=v[max(0,a-22050):a+AUX_WINDOW+22050]
        stats[1]+=1
        if np.max(abs(context))<.0002:
            return np.zeros_like(block)
        stats[0]+=1
        return predict(block)
    return blocks(x,infer,lambda *args:None),stats
