package com.miragecam.module.compat;

import java.nio.ByteBuffer;
import com.miragecam.module.render.YuvPlanes;

/** Writes only actual samples: supports planar, NV12/NV21 aliasing and row padding. */
public final class PlaneBuffers {
    private PlaneBuffers() {}
    private static void validate(byte[] src, int srcStride, int w, int h,
            ByteBuffer dst, int rowStride, int pixelStride) {
        if (src == null || dst == null) throw new IllegalArgumentException("Missing image plane");
        if (w < 0 || h < 0 || srcStride < w || rowStride <= 0 || pixelStride <= 0)
            throw new IllegalArgumentException("Invalid image plane geometry");
        if (w == 0 || h == 0) return;
        long rowBytes=(long)(w-1)*pixelStride+1;
        long srcBytes=(long)(h-1)*srcStride+w;
        long dstBytes=(long)(h-1)*rowStride+rowBytes;
        if (rowBytes>rowStride || srcBytes>src.length || dstBytes>dst.remaining() || dst.isReadOnly())
            throw new IllegalArgumentException("Image plane is too small or read-only");
    }
    public static void writeSingle(byte[] src, int srcStride, int w, int h,
            ByteBuffer dst, int rowStride, int pixelStride) {
        validate(src,srcStride,w,h,dst,rowStride,pixelStride);
        if (w == 0 || h == 0) return;
        ByteBuffer out=dst.slice(); // preserves the caller's position, limit and mark
        if (pixelStride==1 && rowStride==w && srcStride==w) {
            out.put(src,0,w*h);
        } else if (pixelStride==1) {
            for (int row=0; row<h; row++) {
                out.position(row*rowStride);
                out.put(src,row*srcStride,w);
            }
        } else {
            for (int row=0; row<h; row++) {
                int pos=row*rowStride, source=row*srcStride;
                for (int col=0; col<w; col++) out.put(pos+col*pixelStride,src[source+col]);
            }
        }
    }
    public static void writeChroma(YuvPlanes planes, int w, int h,
            ByteBuffer u, int uRow, int uPixel, ByteBuffer v, int vRow, int vPixel) {
        int stride=planes.getUvWidth();
        // Validate both planes before writing, including a shortened final row.
        validate(planes.getU(),stride,w,h,u,uRow,uPixel);
        validate(planes.getV(),stride,w,h,v,vRow,vPixel);
        // No destructive alias probes and no writes into another plane's padding.
        writeSingle(planes.getU(),stride,w,h,u,uRow,uPixel);
        writeSingle(planes.getV(),stride,w,h,v,vRow,vPixel);
    }
}
