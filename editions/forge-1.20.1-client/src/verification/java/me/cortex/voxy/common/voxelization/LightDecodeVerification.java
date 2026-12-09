package me.cortex.voxy.common.voxelization;

import net.minecraft.world.level.chunk.DataLayer; import java.util.*;
/**
 * verifyLightDecode (1.45.1): ArrayLightingSupplier must stay byte-identical to the per-voxel suppliers it replaced
 * (VoxelIngestService.referenceLightingSupplier), over null, empty, homogenous, all-zero and random DataLayers.
 */
public class LightDecodeVerification {
  static ILightingSupplier ref(DataLayer sla, DataLayer bla) {//Same logic as VoxelIngestService.referenceLightingSupplier
    ILightingSupplier supplier = (x,y,z) -> (byte) 0;
    boolean sl = sla != null && !sla.isEmpty(); boolean bl = bla != null && !bla.isEmpty();
    if (sl || bl) {
      if (sl && bl) supplier = (x,y,z)-> { int block = Math.min(15,bla.get(x, y, z)); int sky = Math.min(15,sla.get(x, y, z)); return (byte) (sky|(block<<4)); };
      else if (bl) supplier = (x,y,z)-> { int block = Math.min(15,bla.get(x, y, z)); return (byte) (block<<4); };
      else supplier = (x,y,z)-> { int sky = Math.min(15,sla.get(x, y, z)); return (byte) sky; };
    }
    return supplier;
  }
  static DataLayer make(Random r, int kind) {
    switch (kind) { case 0: return null; case 1: return new DataLayer(); case 2: return new DataLayer(r.nextInt(16));
      default: byte[] d=new byte[2048]; r.nextBytes(d); if (kind==4) Arrays.fill(d,(byte)0); return new DataLayer(d); }
  }
  public static void main(String[] a) {
    Random r = new Random(12345); var fast = new ArrayLightingSupplier(); long cases=0;
    for (int t = 0; t < 20000; t++) {
      DataLayer s = make(r, r.nextInt(5)), b = make(r, r.nextInt(5));
      var R = ref(s, b); fast.fill(s, b);
      for (int i = 0; i <= 0xFFF; i++) { int x=i&0xF, y=(i>>8)&0xF, z=(i>>4)&0xF;
        if (R.supply(x,y,z) != fast.supply(x,y,z)) { System.out.println("MISMATCH t="+t+" i="+i); System.exit(1); } }
      cases++;
    }
    System.out.println("OK: "+cases+" layer pairs x 4096 voxels identical");
  }
}
