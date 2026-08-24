package org.apache.datasketches.kll;

import org.apache.datasketches.tdigest.TDigestDouble;
import org.junit.Test;

import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Random;

import static org.junit.Assert.assertEquals;

public class ExperimentDeterministicMergeTdigest {
  @Test
  public void test() throws NoSuchAlgorithmException {
    Random rnd = new Random();

    TDigestDouble t1 = new TDigestDouble();

    for(int i=0; i<20000; i++) {
      t1.update(rnd.nextFloat());
    }
    byte[] tb1 = t1.toByteArray();

    TDigestDouble t2 = new TDigestDouble();
    for(int i=0; i<20000; i++) {
      t2.update(rnd.nextFloat());
    }
    byte[] tb2 = t2.toByteArray();

    HashSet<BigInteger> digests = new HashSet<>();
    for(int i=0; i<300; i++) {
      TDigestDouble start = new TDigestDouble();

      byte[] h1 = Arrays.copyOf(tb1, tb2.length);
      byte[] h2 = Arrays.copyOf(tb2, tb2.length);

      TDigestDouble kll1 = TDigestDouble.heapify(MemorySegment.ofArray(h1));
      start.merge(kll1);

      TDigestDouble kll2 = TDigestDouble.heapify(MemorySegment.ofArray(h2));
      start.merge(kll2);

      MessageDigest md5 = MessageDigest.getInstance("MD5");

      BigInteger digest = new BigInteger(md5.digest(start.toByteArray()));
      digests.add(digest);
      System.out.println(digest);
    }
    assertEquals(1, digests.size());
  }
}
