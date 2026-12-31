package contour;

import java.util.List;
import contour.terrain.ReuseStats;

/**
 * What a prediction of an area came to.
 *
 * @param complete    every chunk of the area was predicted, without error and within the time allowed. Only then
 *                    are there predictions: what the first-come rule can do to one candidate depends on all the
 *                    others, so a partial list would say too much
 * @param errors      what stopped it, when not complete
 * @param predictions the candidates, in the order of {@link Area#tiles}; empty unless complete
 * @param tiedChunks  chunks in which a biome lookup had several answers
 * @param repeats     how many times such chunks were laid out again, to take the other answers
 * @param reuse       what the terrain reuse of all the threads counted
 */
public record AreaPrediction(Area area, boolean complete, long completedChunks, List<String> errors,
                             List<Prediction> predictions, double wallSeconds, double threadCpuSeconds,
                             long tiedChunks, long repeats, ReuseStats reuse) {}
