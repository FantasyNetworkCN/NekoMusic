"""本地候选：保留主唱样本，按置信度添加辅助全人声中的独立成分。"""
import numpy as np
from scipy import signal, ndimage

RATE = 44100
FFT = 2048
HOP = 512


def ramp(x, lo, hi):
    t = np.clip((x - lo) / (hi - lo), 0, 1)
    return t * t * (3 - 2 * t)


def recover(mixture, lead, vocals):
    if any(a.shape != lead.shape or a.dtype != np.float32 or
           not np.isfinite(a).all() for a in (mixture, lead, vocals)):
        raise ValueError('轨道须为对齐的有限 float32 数据')
    if lead.ndim != 2 or lead.shape[1] != 2 or not len(lead):
        raise ValueError('需要双声道')
    if len(lead) < FFT or not np.any(vocals) or np.array_equal(lead, vocals):
        return lead.copy()
    # 保留半秒以上的边缘上下文，起点对齐原 STFT 跳步。
    active = np.flatnonzero(np.max(np.abs(lead), axis=1) >= .0002)
    if not len(active):
        return lead.copy()
    start = max(0, (active[0]//HOP - 80)*HOP)
    stop = min(len(lead), (active[-1]//HOP + 81)*HOP)
    if start or stop < len(lead):
        out = lead.copy()
        out[start:stop] = _merge(mixture[start:stop], lead[start:stop], vocals[start:stop])
        return out
    return _merge(mixture, lead, vocals)


def _merge(mixture, lead, vocals):
    def spec(a):
        return signal.stft(a.T, RATE, nperseg=FFT, noverlap=FFT-HOP)[2]
    def power(z):
        return (z.real**2 + z.imag**2).mean(axis=0)
    def smooth(z):
        return ndimage.uniform_filter(z, size=(3, 5), mode='nearest')
    x, v, h = map(spec, (mixture, lead, vocals))
    r, d = x - v, h - v
    ph, pv, pr, pd = [smooth(power(z)).clip(0) for z in (h, v, r, d)]
    eps = 1e-12
    # 辅助声部需与主唱以外的原始信号同相，且能解释该时频区域的大部分能量。
    coh = smooth((r * d.conj()).real.mean(axis=0)) / np.sqrt((pr+eps)*(pd+eps))
    mask = ramp(coh, .25, .65) * ramp(pd/(pr+eps), .006, .14)
    mask *= 1-ramp(pv/(ph+eps), .10, .72)
    mask *= ramp(ph, 1e-9, 1e-7)
    mask *= 1-ramp(pd/(pr+eps), 1.1, 2.)
    hz = np.fft.rfftfreq(FFT, 1/RATE)[:, None]
    mask *= ramp(hz, 100, 170) * (1-ramp(hz, 5500, 8250))
    # 拒绝持续时间很短的孤立响应；同一权重处理左右声道。
    mask *= ramp(ndimage.uniform_filter1d(mask, 9, axis=1), .06, .24)
    mask = ndimage.gaussian_filter(mask, (.55, 1.1))
    # 本轮只追随活动主唱，间奏中不单凭辅助模型补音。
    activity = ndimage.maximum_filter1d(power(v).sum(axis=0), size=37)
    mask *= ramp(activity, 1e-6, 1e-4)
    # 仅恢复双声道同相且定位稳定的偏置声像，排除正中的主唱残影和扩散混响。
    left, right = [smooth(abs(channel)**2).clip(0) for channel in d]
    stereo = smooth((d[0]*d[1].conj()).real)/np.sqrt((left+eps)*(right+eps))
    pan = abs(left-right)/(left+right+eps)
    mask *= ramp(stereo, .62, .92)*ramp(pan,.08,.26)*(1-ramp(pan,.91,.995))
    # 估计的声像也要得到原混音残差支持。
    match = (d[0]*r[1]-d[1]*r[0])
    mismatch = smooth(abs(match)**2)/(smooth(pd*pr)+1e-19)
    mask *= 1-ramp(mismatch,.35,1.8)
    # 检查候选频带与主唱旋律的同步性，覆盖常见三度、四度、五度、六度与八度。
    # 只用主唱原有谐波作证据，禁止变调或合成补唱。
    l = np.sqrt(pv)
    q = np.sqrt(pd)
    support = np.zeros_like(q)
    def avg(z):
        return ndimage.uniform_filter1d(z, 25, axis=-1)
    def features(z):
        mean = avg(z)
        norm = np.sqrt(np.maximum(avg(z*z) - mean*mean, 0))
        return mean, norm
    mq, sq = features(q)
    ml, sl = features(l)
    bins = np.arange(len(l))
    total = avg(l.sum(axis=0)) + eps
    confidence = ramp(q,.0001,.001)
    for delta in (-12,-9,-8,-7,-5,-4,-3,3,4,5,7,8,9,12):
        index = np.minimum(np.rint(bins*2**(delta/12)).astype(int),len(l)-1)
        cor = (avg(q*l[index])-mq*ml[index])/(sq*sl[index]+1e-10)
        strength = ramp(l[index],.0002,.0012)*ramp(cor,.70,.93)
        align = strength * confidence
        # 多个频带在同一音程上同步，降低单个器乐音符误判。
        agree = avg(np.sum(align, axis=0))
        # 音程要在多个频带稳定出现，并覆盖足够的主唱频带能量。
        strength *= ramp(agree, 2., 7.)
        balance = avg((align*l[index]).sum(axis=0))/total
        strength *= ramp(balance, .09, .20)
        np.maximum(support,strength,out=support)
    mask *= ndimage.gaussian_filter(support,(.5,1))
    extra = signal.istft(d*mask, RATE, nperseg=FFT, noverlap=FFT-HOP)[1].T[:len(lead)]
    if not np.isfinite(extra).all():
        raise ValueError('和声重建异常')
    return lead + extra


def restore_chorus(x, baseline, aux):
    if any(t.shape != x.shape or t.dtype != np.float32 or not np.isfinite(t).all()
           for t in (x, baseline, aux)) or x.ndim != 2 or x.shape[1] != 2:
        raise ValueError('invalid stereo input')
    if len(x)<RATE:
        return baseline.copy()
    def rms2(z):
        a=np.pad(z,((0,(-len(z))%HOP),(0,0)))
        return ndimage.uniform_filter1d(np.mean(a.reshape(-1,HOP*2)**2,axis=1),65).clip(0)
    p,b,h=map(rms2,(x,baseline,aux))
    g=ramp(h/(p+1e-10),.14,.31)*ramp(h,1e-5,3e-4)*(1-ramp(b/(h+1e-10),.02,.22))
    g=ndimage.gaussian_filter1d(ndimage.minimum_filter1d(g,35),9)
    active=np.flatnonzero(g>0)
    if not len(active):
        return baseline.copy()
    sl=slice(max(0,(active[0]-10)*HOP),min(len(x),(active[-1]+12)*HOP))
    y=aux[sl]
    w=np.interp(np.arange(sl.start,sl.stop),np.arange(len(g))*HOP+HOP//2,g).astype('f')[:,None]
    out=baseline.copy()
    out[sl]+=w*(y-baseline[sl])
    return out
