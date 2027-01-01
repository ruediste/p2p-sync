"""The reference implementations of the metrics, for arrays of 8 bit sRGB."""
import ctypes
import functools

import numpy as np

from encoders import WORK, _pointer


@functools.cache
def _library(name='metrics'):
    library = ctypes.CDLL(str(WORK / 'lib' / f'lib{name}.so'))
    u8 = ctypes.POINTER(ctypes.c_uint8)
    library.ssimulacra2.restype = library.butteraugli.restype = ctypes.c_double
    library.ssimulacra2.argtypes = [u8, u8, ctypes.c_size_t, ctypes.c_size_t]
    library.butteraugli.argtypes = [u8, u8, ctypes.c_size_t, ctypes.c_size_t, ctypes.c_float, ctypes.POINTER(ctypes.c_float)]
    return library


def ssimulacra2(a, b, reference=False):
    """Without the rounding errors of the reference implementation, unless it is requested, see exact_blur.cc"""
    a, b = np.ascontiguousarray(a), np.ascontiguousarray(b)
    assert a.shape == b.shape
    return _library('metrics' if reference else 'metrics_exact').ssimulacra2(_pointer(a), _pointer(b), a.shape[1], a.shape[0])


def butteraugli_map(a, b, intensity=80):
    a, b = np.ascontiguousarray(a), np.ascontiguousarray(b)
    assert a.shape == b.shape
    result = np.empty(a.shape[:2], np.float32)
    _library().butteraugli(_pointer(a), _pointer(b), a.shape[1], a.shape[0], intensity, result.ctypes.data_as(ctypes.POINTER(ctypes.c_float)))
    return result


def norm3(diff):
    """The 3-norm as calculated by butteraugli_main: the mean of the norms with the powers 3, 6 and 12"""
    d = diff.astype(np.float64)
    return float(sum(np.mean(d ** p) ** (1 / p) for p in (3, 6, 12)) / 3)


@functools.cache
def _cvvdp(display):
    import torch
    import pycvvdp
    torch.set_num_threads(1)
    return pycvvdp.cvvdp(display_name=display, device=torch.device('cpu'))


def cvvdp(a, b, display='standard_fhd'):
    """10 means identical"""
    import torch
    with torch.no_grad():
        return float(_cvvdp(display).predict(b, a, dim_order='HWC')[0])
