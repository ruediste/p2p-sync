"""The encoders to compare. All of them take and return arrays of 8 bit RGB, without scaling."""
import ctypes
import io
from pathlib import Path

import numpy as np
from PIL import Image

HERE = Path(__file__).resolve().parent
WORK = HERE / 'work'
Image.MAX_IMAGE_PIXELS = None


def _pointer(array):
    return array.ctypes.data_as(ctypes.POINTER(ctypes.c_uint8))


def _library(name):
    library = ctypes.CDLL(str(WORK / 'lib' / f'lib{name}.so'))
    library.encode_jpeg.restype = ctypes.c_long
    library.encode_jpeg.argtypes = [ctypes.POINTER(ctypes.c_uint8), ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                                    ctypes.POINTER(ctypes.POINTER(ctypes.c_uint8))]
    library.free_jpeg.argtypes = [ctypes.POINTER(ctypes.c_uint8)]
    return library


def _native_jpeg(name, subsampling):
    library = _library(name)

    def encode(rgb, quality):
        rgb = np.ascontiguousarray(rgb)
        out = ctypes.POINTER(ctypes.c_uint8)()
        size = library.encode_jpeg(_pointer(rgb), rgb.shape[1], rgb.shape[0], quality, subsampling, ctypes.byref(out))
        data = ctypes.string_at(out, size)
        library.free_jpeg(out)
        return data
    return encode


def _pillow(format, **options):
    def encode(rgb, quality):
        out = io.BytesIO()
        Image.fromarray(rgb).save(out, format, quality=quality, **options)
        return out.getvalue()
    return encode


def _avif(full_color, speed=6):
    """libaom, by the library which is also used by the desktop and the app"""
    library = ctypes.CDLL(str(WORK / 'lib' / 'libphotoencoders.so'))
    bytes_pointer = ctypes.POINTER(ctypes.c_uint8)
    library.encoders_avif.restype = ctypes.c_int64
    library.encoders_avif.argtypes = [bytes_pointer] + [ctypes.c_int32] * 7 + [bytes_pointer, ctypes.c_int32] * 3 + [ctypes.POINTER(bytes_pointer)]
    library.encoders_free.argtypes = [bytes_pointer]

    def encode(rgb, quality):
        rgba = np.dstack([rgb, np.full(rgb.shape[:2], 255, np.uint8)])
        out = bytes_pointer()
        size = library.encoders_avif(_pointer(rgba), rgb.shape[1], rgb.shape[0], rgb.shape[1] * 4, quality, full_color, speed, 1,
                                     None, 0, None, 0, None, 0, ctypes.byref(out))
        if size < 0:
            raise IOError('AVIF encoding failed')
        data = ctypes.string_at(out, size)
        library.encoders_free(out)
        return data
    return encode


# name: (encoder, lowest and highest quality of the search). The lowest ones are only needed for targets like 45
CODECS = {
    'jpeg420': (_pillow('JPEG', subsampling='4:2:0'), 5, 98),   # libjpeg-turbo, as Bitmap.compress. ImageIO is similar
    'jpeg444': (_pillow('JPEG', subsampling='4:4:4'), 5, 98),
    'jpegli420': (_native_jpeg('jpegli', 420), 5, 98),
    'jpegli444': (_native_jpeg('jpegli', 444), 5, 98),
    'mozjpeg420': (_native_jpeg('mozjpeg', 420), 5, 98),
    'mozjpeg444': (_native_jpeg('mozjpeg', 444), 5, 98),
    'webp': (_pillow('WEBP', method=4), 1, 100),
    'avif420': (_avif(0), 5, 98),
    'avif444': (_avif(1), 5, 98),
}


def encode(codec, rgb, quality):
    return CODECS[codec][0](rgb, quality)


def _decode_avif(data, width, height):
    """By the included library, as the desktop and avif420lib of the app. Pillow rounds differently, which is invisible but
    lowers the score by up to 3.5 points near 90"""
    library = ctypes.CDLL(str(WORK / 'lib' / 'libphotoencoders.so'))
    bytes_pointer = ctypes.POINTER(ctypes.c_uint8)
    library.encoders_decode_avif.restype = ctypes.c_int32
    library.encoders_decode_avif.argtypes = [bytes_pointer, ctypes.c_int64, bytes_pointer, ctypes.c_int32, ctypes.c_int32]
    rgba = np.empty((height, width, 4), np.uint8)
    if library.encoders_decode_avif(_pointer(np.frombuffer(data, np.uint8)), len(data), _pointer(rgba), width, height):
        raise IOError('AVIF decoding failed')
    return np.ascontiguousarray(rgba[:, :, :3])


def decode(data):
    if data[4:12] == b'ftypavif':
        return _decode_avif(data, *Image.open(io.BytesIO(data)).size)
    return np.asarray(Image.open(io.BytesIO(data)).convert('RGB'))
