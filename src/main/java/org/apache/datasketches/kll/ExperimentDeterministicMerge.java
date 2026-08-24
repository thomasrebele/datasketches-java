package org.apache.datasketches.kll;

import org.apache.datasketches.quantilescommon.QuantilesFloatsAPI;

import java.lang.foreign.MemorySegment;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

public class ExperimentDeterministicMerge {

  private static class Distribution {
    /** A sorted array of floats */
    float[] values;

    static Distribution createUniformDistribution(int n, float min, float max, long seed) {
      Distribution result = new Distribution();
      result.values = new float[n];
      Random r = new Random(seed);
      for(int i=0; i<n; i++) {
        float f = r.nextFloat(min, max);
        result.values[i] = f;
      }
      Arrays.sort(result.values);
      return result;
    }

    static Distribution createGaussianDistribution(int n, float mean, float stddev, long seed) {
      Distribution result = new Distribution();
      result.values = new float[n];
      Random r = new Random(seed);
      for(int i=0; i<n; i++) {
        float f = (float)r.nextGaussian(mean, stddev);
        result.values[i] = f;
      }
      Arrays.sort(result.values);
      return result;
    }

    /** @return the distribution with an additional value repeated n times */
    Distribution withSkew(int n, float val) {
      Distribution result = new Distribution();
      float[] newValues = new float[values.length+n];

      System.arraycopy(values, 0, newValues, 0, values.length);
      for(int i=values.length; i<newValues.length; i++) {
        newValues[i] = val;
      }
      result.values = newValues;
      return result;
    }

    /**
     * Create n KLL sketches and feed them the values of the distribution.
     * The values are fed in increasing order to a randomly chosen sketch.
     */
    List<byte[]> createSketchesLinearly(int numSketches, long seed) {
      List<KllFloatsSketch> sketches = new ArrayList<>();
      for(int i=0; i<numSketches; i++) {
        sketches.add(KllFloatsSketch.newHeapInstance());
      }
      Random r = new Random(seed);
      for(Float v : values) {
        int sketchIdx = r.nextInt(numSketches);
        sketches.get(sketchIdx).update(v);
      }
      return sketches.stream().map(KllFloatsSketch::toByteArray).toList();
    }

    /**
     * Create n KLL sketches and feed them the values of the distribution.
     * The values are fed in a random order to a randomly chosen sketch.
     */
    List<byte[]> createSketchesRandomly(int numSketches, long seed) {
      List<KllFloatsSketch> sketches = new ArrayList<>();
      for(int i=0; i<numSketches; i++) {
        sketches.add(KllFloatsSketch.newHeapInstance());
      }
      Random r = new Random(seed);
      for(Float v : randomize(values, r.nextLong())) {
        int sketchIdx = r.nextInt(numSketches);
        sketches.get(sketchIdx).update(v);
      }
      return sketches.stream().map(KllFloatsSketch::toByteArray).toList();
    }

    /**
     * Create n KLL sketches and feed them the values of the distribution.
     * The first sketch gets the smallest values, the second sketch the next smallest values, and so on.
     * Every sketch gets about same number of values (+-1).
     */
    List<byte[]> createSketchesSequentially(int numSketches) {
      int[] itemCount = new int[numSketches];
      int remain = values.length;
      for(int i=0; i<itemCount.length; i++) {
        itemCount[i] = remain/numSketches;
        remain -= itemCount[i];
        numSketches-=1;
      }
      return createSketchesSequentially(itemCount);
    }

    List<byte[]> createSketchesSequentially(int[] itemCount) {
      List<KllFloatsSketch> sketches = new ArrayList<>();
      for(int i=0; i<itemCount.length; i++) {
        sketches.add(KllFloatsSketch.newHeapInstance());
      }
      int sketchIdx = -1;
      int currentRemain = 0;
      for(Float v : values) {
        while(currentRemain == 0) {
          sketchIdx+=1;
          currentRemain=itemCount[sketchIdx];
        }
        sketches.get(sketchIdx).update(v);
        currentRemain -= 1;
      }
      // check that all items have been used
      if(currentRemain != 0 || sketchIdx != itemCount.length-1) {
        int sum = Arrays.stream(itemCount).sum();
        throw new IllegalStateException(values.length + " sum " + sum);
      }
      return sketches.stream().map(KllFloatsSketch::toByteArray).toList();
    }

    /** @return a copy of the values, but in a random order */
    private float[] randomize(float[] values, long seed) {
      float[] c = Arrays.copyOf(values, values.length);
      // Fisher-Yates-Shuffle, see https://stackoverflow.com/a/18456998
      int index;
      float temp;
      Random random = new Random(seed);
      for (int i = c.length - 1; i > 0; i--)
      {
        index = random.nextInt(i + 1);
        temp = c[index];
        c[index] = c[i];
        c[i] = temp;
      }
      return c;
    }

    /** Calculates the error of the quantiles sketch */
    RankError calculateError(QuantilesFloatsAPI sketch) {
      double maxError = 0;
      double minError = Double.MAX_VALUE;
      double errorSum = 0;

      final double n = values.length;
      for(int i=0; i<values.length; i++) {
        float v = values[i];
        double expectedRank = (i+1)/n;
        double error = Math.abs(expectedRank-sketch.getRank(v));
        maxError = Math.max(maxError, error);
        minError = Math.min(minError, error);
        errorSum += error;
      }

      return new RankError(minError, maxError, errorSum/n);
    }
  }

  private record RankError(double minError, double maxError, double avgError){
    static DecimalFormat FORMAT = new DecimalFormat("0.00%");

    /**
     * Format as percentage with two digits after the comma.
     */
    private static String format(double v) {
      return FORMAT.format(v);
    }

    @Override
    public String toString() {
      return "avg error " + format(avgError) + " max error " + format(maxError);
    }
  }

  /**
   * Merges the sketches.
   * @param seed if no seed is specified, i.e., Optional.empty(), then use {@link KllFloatsSketch#merge(KllSketch)}
   */
  public static KllFloatsSketch merge(List<byte[]> sketches, Optional<Long> seed) {
    Random random = seed.isEmpty() ? null : new Random(seed.get());
    return merge(sketches, random);
  }

  private static KllFloatsSketch merge(List<byte[]> sketches, Random random) {
    KllFloatsSketch start = KllFloatsSketch.newHeapInstance();
    for(byte[] b : sketches) {
      byte[] copy = Arrays.copyOf(b, b.length);
      KllFloatsSketch toAdd = KllFloatsSketch.heapify(MemorySegment.ofArray(copy));
      if(random == null) {
        start.merge(toAdd);
      }
      else {
        start.merge(toAdd, random);
      }
    }
    return start;
  }

  /**
   * Merges the sketches with a deterministic mock random number generator.
   * The RNG alternatively returns 0 and 1, i.e., it only produces the following two series:
   * <ul>
   *   <li>0,1,0,1,0,1,0,1,etc.</li>
   *   <li>1,0,1,0,1,0,1,0,etc.</li>
   * </ul>
   */
  public static KllFloatsSketch mergeAlternating(List<byte[]> sketches, long seed) {
    AtomicLong counter = new AtomicLong(Math.abs(seed));
    Random random = new Random(1) {
      @Override
      public int nextInt(int bond) {
        long i = counter.incrementAndGet();
        return (int)((i%3)%2);
      }
    };

    return merge(sketches, random);
  }

  private static KllFloatsSketch mergeIncorrectUseOfRNG(List<byte[]> sketches, long seed) {
    KllFloatsSketch start = KllFloatsSketch.newHeapInstance();
    for(byte[] b : sketches) {
      Random random = new Random(seed);
      byte[] copy = Arrays.copyOf(b, b.length);
      KllFloatsSketch toAdd = KllFloatsSketch.heapify(MemorySegment.ofArray(copy));
      start.merge(toAdd, random);
    }
    return start;
  }


  static void main() {
    long seed = System.nanoTime();
    Random r = new Random(seed);
    System.out.println("using seed: " + seed + "\n");

    // uniform distribution
    {
      System.out.println("uniform distribution, added linearly");
      Distribution d = Distribution.createUniformDistribution(1_000_000, -10000, 10000, r.nextLong());
      List<byte[]> sketches = d.createSketchesLinearly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("uniform distribution, added randomly");
      Distribution d = Distribution.createUniformDistribution(1_000_000, -10000, 10000, r.nextLong());
      List<byte[]> sketches = d.createSketchesRandomly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("uniform distribution, added sequentially");
      Distribution d = Distribution.createUniformDistribution(1_000_000, -10000, 10000, r.nextLong());
      List<byte[]> sketches = d.createSketchesSequentially(100_000);
      runExperiment(d, sketches, r);
    }

    // gaussian distribution
    {
      System.out.println("gaussian distribution, added linearly");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong());
      List<byte[]> sketches = d.createSketchesLinearly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("gaussian distribution, added randomly");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong());
      List<byte[]> sketches = d.createSketchesRandomly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("gaussian distribution, added sequentially");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong());
      List<byte[]> sketches = d.createSketchesSequentially(100_000);
      runExperiment(d, sketches, r);
    }

    // gaussian distribution with skew
    {
      System.out.println("skewed gaussian distribution, added linearly");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong())
          .withSkew(100_000, (float)r.nextGaussian(10500, 500));
      List<byte[]> sketches = d.createSketchesLinearly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("skewed gaussian distribution, added randomly");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong())
          .withSkew(100_000, (float)r.nextGaussian(10500, 500));
      List<byte[]> sketches = d.createSketchesRandomly(100_000, r.nextLong());
      runExperiment(d, sketches, r);
    }

    {
      System.out.println("skewed gaussian distribution, added sequentially");
      Distribution d = Distribution.createGaussianDistribution(1_000_000, 10000, 1000, r.nextLong())
          .withSkew(100_000, (float)r.nextGaussian(10500, 500));
      List<byte[]> sketches = d.createSketchesSequentially(100_000);
      runExperiment(d, sketches, r);
    }
  }

  private static void runExperiment(Distribution d, List<byte[]> sketches, Random r) {
    for (int i = 0; i < 10; i++) {
      KllFloatsSketch deterministicMerge = merge(sketches, Optional.of(r.nextLong()));
      RankError deterministicError = d.calculateError(deterministicMerge);
      System.out.println("deterministic:  " + deterministicError);
    }

    long alternatingSeed = r.nextLong();
    for (int i = 0; i < 4; i++) {
      KllFloatsSketch alternatingMerge = mergeAlternating(sketches, alternatingSeed+i);
      RankError originalError = d.calculateError(alternatingMerge);
      System.out.println("alternating:       " + originalError);
    }

    for (int i = 0; i < 10; i++) {
      KllFloatsSketch originalMerge = merge(sketches, Optional.empty());
      RankError originalError = d.calculateError(originalMerge);
      System.out.println("original:       " + originalError);
    }

    for (int i = 0; i < 3; i++) {
      KllFloatsSketch incorrectMerge = mergeIncorrectUseOfRNG(sketches, r.nextLong());
      RankError originalError = d.calculateError(incorrectMerge);
      System.out.println("incorrect use of RNG:       " + originalError);
    }

    System.out.println();
  }

}
