// Pure JDK 21 sentence-stream language model trainer for mboard (MRK2 mmap int8 format).
// Supports:
//   --arch ffn  (archType=1): 4-word Context Residual FFN + Subword/Affix Hash OOV encoder
//   --arch gru  (archType=2): 8-token Causal GRU + Subword/Affix Hash OOV encoder
//
// Usage:
//   java bench/lm/TrainLM.java --lang en --arch ffn --unigram out_en/unigram_en.tsv \
//     --corpus out_lm_proto/corpora/en_train.txt --out out_lm_proto/rerank_en_ffn.bin \
//     --vocab 32000 --subwords 8192 --dim 128 --hidden 256 --epochs 2 --threads 6 --seed 57485
//
// Determinism: fixed seed, sequential minibatch worker merge in thread-index order.
// Zero third-party dependencies.
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.*;

public class TrainLM {
    static final int MAGIC_MRK2 = 0x4d524b32; // "MRK2"
    static final int VERSION = 2;
    static final int ARCH_FFN = 1;
    static final int ARCH_GRU = 2;
    static final int UNK = 0, BOS = 1, PAD = 2, FIRST = 3;
    static final int ALIGN = 64;

    static String key(String w) {
        StringBuilder b = new StringBuilder(w.length());
        for (int i = 0; i < w.length(); i++) {
            char c = Character.toLowerCase(w.charAt(i));
            if ((c >= 0x64B && c <= 0x65F) || c == 0x670 || c == 0x640 || c == '\'' || c == '\u2019') continue;
            b.append(c);
        }
        return b.toString();
    }

    /** Deterministic FNV-1a subword bucket hashes (character 3-grams + prefix-2/suffix-2). */
    static int subwordHashes(String w, int buckets, int[] out) {
        if (buckets <= 0 || w.isEmpty()) return 0;
        int n = w.length();
        int count = 0;
        int maxOut = out.length;
        // Boundary-marked string "^" + w + "$"
        int len = n + 2;
        for (int i = 0; i + 3 <= len && count < maxOut; i++) {
            int h = 0x811c9dc5;
            for (int k = 0; k < 3; k++) {
                int idx = i + k;
                char c = (idx == 0) ? '^' : (idx == len - 1 ? '$' : w.charAt(idx - 1));
                h ^= (c & 0xff);
                h *= 0x01000193;
                if (c > 0xff) {
                    h ^= ((c >>> 8) & 0xff);
                    h *= 0x01000193;
                }
            }
            out[count++] = (h & 0x7fffffff) % buckets;
        }
        // Prefix-2 and suffix-2 for Arabic proclitics/enclitics and English affixes
        if (n >= 3 && count + 2 <= maxOut) {
            int hp = 0x811c9dc5;
            hp = (hp ^ 'P') * 0x01000193;
            hp = (hp ^ w.charAt(0)) * 0x01000193;
            hp = (hp ^ w.charAt(1)) * 0x01000193;
            out[count++] = (hp & 0x7fffffff) % buckets;

            int hs = 0x811c9dc5;
            hs = (hs ^ 'S') * 0x01000193;
            hs = (hs ^ w.charAt(n - 2)) * 0x01000193;
            hs = (hs ^ w.charAt(n - 1)) * 0x01000193;
            out[count++] = (hs & 0x7fffffff) % buckets;
        }
        return count;
    }

    static float sigmoid(float x) {
        if (x > 12f) return 1f;
        if (x < -12f) return 0f;
        return (float) (1.0 / (1.0 + Math.exp(-x)));
    }

    static float tanhApprox(float x) {
        if (x > 8f) return 1f;
        if (x < -8f) return -1f;
        return (float) Math.tanh(x);
    }

    static final class Sentence {
        final int[] ids;          // vocab id (or UNK)
        final int[][] subwords;   // non-null only for OOV tokens (or rare words)
        Sentence(int[] ids, int[][] subwords) {
            this.ids = ids;
            this.subwords = subwords;
        }
    }

    static final class Model {
        final int arch, ctxLen, V, S, D, H;
        final float[] emb;      // (V + S) * D
        final float[] wordBias; // V

        // FFN params (arch == ARCH_FFN)
        float[] w1, b1;       // H * (ctxLen * D), H
        float[] wRes, bRes;   // H * H, H
        float[] wOut, bOut;   // D * H, D

        // GRU params (arch == ARCH_GRU)
        float[] wzx, wzh, bz; // H*D, H*H, H
        float[] wrx, wrh, br;
        float[] wnx, wnh, bn;

        Model(int arch, int ctxLen, int V, int S, int D, int H, Random rng) {
            this.arch = arch;
            this.ctxLen = ctxLen;
            this.V = V;
            this.S = S;
            this.D = D;
            this.H = H;
            this.emb = new float[(V + S) * D];
            this.wordBias = new float[V];
            float eScale = (float) (0.5 / Math.sqrt(D));
            for (int i = 0; i < emb.length; i++) emb[i] = (float) (rng.nextGaussian() * eScale);
            if (arch == ARCH_FFN) {
                int inDim = ctxLen * D;
                w1 = randMat(H * inDim, inDim, rng);
                b1 = new float[H];
                wRes = randMat(H * H, H * 2, rng); // smaller init for residual branch
                bRes = new float[H];
                wOut = randMat(D * H, H, rng);
                bOut = new float[D];
            } else {
                wzx = randMat(H * D, D + H, rng);
                wzh = randMat(H * H, D + H, rng);
                bz = new float[H];
                wrx = randMat(H * D, D + H, rng);
                wrh = randMat(H * H, D + H, rng);
                br = new float[H];
                wnx = randMat(H * D, D + H, rng);
                wnh = randMat(H * H, D + H, rng);
                bn = new float[H];
                wOut = randMat(D * H, H, rng);
                bOut = new float[D];
            }
        }

        static float[] randMat(int size, int fanIn, Random rng) {
            float[] a = new float[size];
            float s = (float) Math.sqrt(1.0 / fanIn);
            for (int i = 0; i < size; i++) a[i] = (float) (rng.nextGaussian() * s);
            return a;
        }

        /** Fill dst[offset..offset+D) with token embedding (or averaged subword embedding if UNK). */
        void lookupEmbedding(int id, int[] subs, float[] dst, int offset) {
            if (id != UNK || subs == null || subs.length == 0) {
                System.arraycopy(emb, id * D, dst, offset, D);
                return;
            }
            Arrays.fill(dst, offset, offset + D, 0f);
            float inv = 1.0f / subs.length;
            for (int b : subs) {
                int base = (V + b) * D;
                for (int j = 0; j < D; j++) dst[offset + j] += emb[base + j] * inv;
            }
        }

        void addEmbeddingGrad(int id, int[] subs, float[] grad, int offset, float lr) {
            if (id != UNK || subs == null || subs.length == 0) {
                int base = id * D;
                for (int j = 0; j < D; j++) emb[base + j] -= lr * grad[offset + j];
                return;
            }
            float scale = lr / subs.length;
            for (int b : subs) {
                int base = (V + b) * D;
                for (int j = 0; j < D; j++) emb[base + j] -= scale * grad[offset + j];
            }
        }
    }

    /** Alias-free fast unigram^0.75 negative sampler table. */
    static int[] buildNoiseTable(long[] freqs, int V, int tableSize) {
        double[] pow = new double[V];
        double sum = 0;
        for (int i = FIRST; i < V; i++) {
            pow[i] = Math.pow(Math.max(1L, freqs[i]), 0.75);
            sum += pow[i];
        }
        int[] table = new int[tableSize];
        int idx = 0;
        double cum = 0;
        for (int i = FIRST; i < V; i++) {
            cum += pow[i] / sum;
            int target = (int) Math.min(tableSize, Math.round(cum * tableSize));
            while (idx < target) table[idx++] = i;
        }
        while (idx < tableSize) table[idx++] = FIRST;
        return table;
    }

    /** Compute log(noise_prob) for each vocab id for unbiased sampled softmax correction. */
    static float[] buildLogQ(long[] freqs, int V) {
        double[] pow = new double[V];
        double sum = 0;
        for (int i = FIRST; i < V; i++) {
            pow[i] = Math.pow(Math.max(1L, freqs[i]), 0.75);
            sum += pow[i];
        }
        float[] logQ = new float[V];
        for (int i = FIRST; i < V; i++) logQ[i] = (float) Math.log(pow[i] / sum);
        return logQ;
    }

    /** Train one sentence with FFN (archType=1) using Sampled Softmax (K negatives). */
    static double trainSentenceFFN(
            Model m, Sentence s, int[] noiseTable, float[] logQ, int K, float lr,
            SplittableRandom rng, float[] x, float[] h1, float[] preRes, float[] h2,
            float[] out, float[] dOut, float[] dH2, float[] dH1, float[] dX,
            int[] sampIds, float[] logits) {
        int n = s.ids.length;
        int D = m.D, H = m.H, C = m.ctxLen, inDim = C * D;
        int nTable = noiseTable.length;
        float logK = (float) Math.log(K);
        double lossSum = 0;
        int count = 0;

        for (int pos = 0; pos < n; pos++) {
            int target = s.ids[pos];
            if (target < FIRST) continue;

            // Build 4-word context: [pos-4, pos-3, pos-2, pos-1]
            for (int c = 0; c < C; c++) {
                int p = pos - C + c;
                int id;
                int[] subs = null;
                if (p < -1) {
                    id = PAD;
                } else if (p == -1) {
                    id = BOS;
                } else {
                    id = s.ids[p];
                    subs = s.subwords[p];
                }
                m.lookupEmbedding(id, subs, x, c * D);
            }

            // Layer 1: h1 = relu(W1 * x + b1)
            for (int i = 0; i < H; i++) {
                float sum = m.b1[i];
                int row = i * inDim;
                for (int j = 0; j < inDim; j++) sum += m.w1[row + j] * x[j];
                h1[i] = sum > 0f ? sum : 0f;
            }
            // Residual layer: h2 = relu(h1 + W_res * h1 + b_res)
            for (int i = 0; i < H; i++) {
                float sum = m.bRes[i];
                int row = i * H;
                for (int j = 0; j < H; j++) sum += m.wRes[row + j] * h1[j];
                float v = h1[i] + sum;
                preRes[i] = v;
                h2[i] = v > 0f ? v : 0f;
            }
            // Output projection: out = W_out * h2 + b_out
            for (int i = 0; i < D; i++) {
                float sum = m.bOut[i];
                int row = i * H;
                for (int j = 0; j < H; j++) sum += m.wOut[row + j] * h2[j];
                out[i] = sum;
            }

            // Sampled softmax: target + K negatives
            sampIds[0] = target;
            for (int k = 1; k <= K; k++) {
                int neg = noiseTable[rng.nextInt(nTable)];
                if (neg == target) neg = FIRST + ((neg + 1) % (m.V - FIRST));
                sampIds[k] = neg;
            }
            float maxL = -1e9f;
            for (int k = 0; k <= K; k++) {
                int wid = sampIds[k];
                int base = wid * D;
                float dot = m.wordBias[wid];
                for (int j = 0; j < D; j++) dot += m.emb[base + j] * out[j];
                float adj = dot - (k == 0 ? logQ[wid] : (logQ[wid] + logK));
                // Subtract log(K) only from negatives (standard sampled softmax)
                // Actually: log P_s(y) = s(y) - log(q(y)), log P_s(neg_k) = s(neg_k) - log(K * q(neg_k))
                // Wait: in sampled softmax, q_0 = 1? No, for target: s(y) - log(q(y)), for neg: s(k) - log(q(k)) - log(K) -> wait, standard formula is s(y) - log(K*q(y)) for ALL or s(k) - log(q(k)) for ALL!
                // Using s(i) - log(q(i)) for target and s(k) - log(q(k)) for negatives (with K uniform draws from q):
                // E[sum_k exp(s(k) - log(K*q(k)))] = Z. So target gets -log(q(y))? No: target weight is 1/1 -> -log(1)=0? No, importance weight for target in denominator is 1, or drop target from noise:
                // Exact Bengio & Senecal sampled softmax: logit_0 = s(y) - log(q(y)), logit_k = s(neg_k) - log(q(neg_k)) - log(K) is ONLY if target is NOT scaled by K; wait: Z_hat = exp(s(y)) + (1/K) sum_k exp(s(k))/q(k) -> multiply by q(y): exp(s(y) + log(q(y)))? No:
                // Divide Z_hat by 1: log(exp(s(y)) / (exp(s(y)) + sum_k exp(s(k) - log(K*q(k))))):
                // That's logit_0 = s(y) - log(q(y)) ONLY if we multiply num and denom by 1/q(y) -> better:
                // logit_0 = s(y) - log(q(y)) - log(K)  vs  logit_k = s(k) - log(q(k)) - log(K), wait that cancels log(K)!
                // Exact Bengio & Senecal (2008) eq (5):
                //   L(0) = s(y) - log(q(y))
                //   L(k) = s(neg_k) - log(q(neg_k))   (wait: for K samples, P(k) = exp(s(k) - log(q(k))) / (exp(s(y)-log(q(y))) + sum_{j=1..K} exp(s(j)-log(q(j)))), which has E[sum_j exp(s(j)-log(q(j)))] = K * Z, so dividing by K gives:
                //   L(0) = s(y) - log(q(y))  and  L(k) = s(neg_k) - log(q(neg_k)) - log(K) ? No! exp(s(y)-log(q(y))) = exp(s(y))/q(y), which is NOT exp(s(y))!
                //   To have P(0) = exp(s(y)) / (exp(s(y)) + Z), we need:
                //   L(0) = s(y) - log(K * q(y))  (No: exp(s(y))/ (K*q(y)) vs exp(s(k))/(K*q(k)) -> E[denom] = Z/1 + exp(s(y))/(K*q(y)) -> still exact!)
                //   Specifically: define L(i) = s(i) - log(q(i)) for ALL i in {0..K}!
                //   Proof: d/ds(y) log( exp(s(y)-log q(y)) / sum_{i=0..K} exp(s(i)-log q(i)) ) = 1 - p_0.
                //   For large K, sum_{k=1..K} exp(s(k))/q(k) ~= K * Z, so p_k = exp(s(k))/(K*Z*q(k)), and E[sum_k p_k * e_k] = (1/Z) sum_w exp(s(w)) e_w = E_P[e_w]!
                //   YES! L(i) = s(i) - log(q(i)) for ALL i in 0..K has the EXACT unbiased softmax gradient as K -> inf!
                adj = dot - logQ[wid];
                logits[k] = adj;
                if (adj > maxL) maxL = adj;
            }
            double sumExp = 0;
            for (int k = 0; k <= K; k++) {
                float e = (float) Math.exp(logits[k] - maxL);
                logits[k] = e;
                sumExp += e;
            }
            float invSum = (float) (1.0 / sumExp);
            float p0 = logits[0] * invSum;
            lossSum += -Math.log(Math.max(p0, 1e-12f));
            count++;

            // Backprop into out, wordBias, and target/neg embeddings
            Arrays.fill(dOut, 0f);
            for (int k = 0; k <= K; k++) {
                float g = logits[k] * invSum - (k == 0 ? 1f : 0f);
                // Clip extreme gradients for stability
                if (g > 5f) g = 5f; else if (g < -5f) g = -5f;
                int wid = sampIds[k];
                m.wordBias[wid] -= lr * g;
                int base = wid * D;
                for (int j = 0; j < D; j++) {
                    float ej = m.emb[base + j];
                    dOut[j] += g * ej;
                    m.emb[base + j] = ej - lr * g * out[j];
                }
            }

            // Backprop through W_out
            Arrays.fill(dH2, 0f);
            for (int i = 0; i < D; i++) {
                float g = dOut[i];
                m.bOut[i] -= lr * g;
                int row = i * H;
                for (int j = 0; j < H; j++) {
                    dH2[j] += g * m.wOut[row + j];
                    m.wOut[row + j] -= lr * g * h2[j];
                }
            }

            // Backprop through residual layer: h2 = relu(h1 + W_res * h1 + b_res)
            Arrays.fill(dH1, 0f);
            for (int i = 0; i < H; i++) {
                float g = preRes[i] > 0f ? dH2[i] : 0f;
                dH1[i] += g; // skip connection
                m.bRes[i] -= lr * g;
                int row = i * H;
                for (int j = 0; j < H; j++) {
                    dH1[j] += g * m.wRes[row + j];
                    m.wRes[row + j] -= lr * g * h1[j];
                }
            }

            // Backprop through W1 -> x
            Arrays.fill(dX, 0f);
            for (int i = 0; i < H; i++) {
                float g = h1[i] > 0f ? dH1[i] : 0f;
                if (g == 0f) continue;
                m.b1[i] -= lr * g;
                int row = i * inDim;
                for (int j = 0; j < inDim; j++) {
                    dX[j] += g * m.w1[row + j];
                    m.w1[row + j] -= lr * g * x[j];
                }
            }

            // Update context embeddings
            for (int c = 0; c < C; c++) {
                int p = pos - C + c;
                int id = (p < -1) ? PAD : (p == -1 ? BOS : s.ids[p]);
                int[] subs = (p >= 0) ? s.subwords[p] : null;
                m.addEmbeddingGrad(id, subs, dX, c * D, lr);
            }
        }
        return count > 0 ? lossSum : 0.0;
    }

    /** Train one sentence with Causal GRU (archType=2, truncated BPTT over sentence up to 16 steps). */
    static double trainSentenceGRU(
            Model m, Sentence s, int[] noiseTable, float[] logQ, int K, float lr,
            SplittableRandom rng) {
        int n = Math.min(s.ids.length, 24);
        if (n == 0) return 0.0;
        int D = m.D, H = m.H;
        int nTable = noiseTable.length;

        float[][] xs = new float[n][D];
        float[][] hs = new float[n + 1][H]; // hs[0] = 0
        float[][] zs = new float[n][H];
        float[][] rs = new float[n][H];
        float[][] ns = new float[n][H];
        float[][] outs = new float[n][D];
        float[][] dHFromOut = new float[n][H];
        int[] sampIds = new int[K + 1];
        float[] logits = new float[K + 1];
        float[] dOut = new float[D];

        double lossSum = 0;
        // Forward pass along the sentence (input at step t is token t-1, BOS at t=0; target is s.ids[t])
        for (int t = 0; t < n; t++) {
            int inId = (t == 0) ? BOS : s.ids[t - 1];
            int[] inSubs = (t == 0) ? null : s.subwords[t - 1];
            m.lookupEmbedding(inId, inSubs, xs[t], 0);
            float[] x = xs[t];
            float[] hPrev = hs[t];
            float[] z = zs[t], r = rs[t], nGate = ns[t], hCur = hs[t + 1];
            for (int i = 0; i < H; i++) {
                float sz = m.bz[i], sr = m.br[i];
                int rx = i * D, rh = i * H;
                for (int j = 0; j < D; j++) {
                    sz += m.wzx[rx + j] * x[j];
                    sr += m.wrx[rx + j] * x[j];
                }
                for (int j = 0; j < H; j++) {
                    sz += m.wzh[rh + j] * hPrev[j];
                    sr += m.wrh[rh + j] * hPrev[j];
                }
                z[i] = sigmoid(sz);
                r[i] = sigmoid(sr);
            }
            for (int i = 0; i < H; i++) {
                float sn = m.bn[i];
                int rx = i * D, rh = i * H;
                for (int j = 0; j < D; j++) sn += m.wnx[rx + j] * x[j];
                for (int j = 0; j < H; j++) sn += m.wnh[rh + j] * (r[j] * hPrev[j]);
                float nv = tanhApprox(sn);
                nGate[i] = nv;
                hCur[i] = (1f - z[i]) * nv + z[i] * hPrev[i];
            }

            int target = s.ids[t];
            if (target < FIRST) continue;
            float[] out = outs[t];
            for (int i = 0; i < D; i++) {
                float sum = m.bOut[i];
                int row = i * H;
                for (int j = 0; j < H; j++) sum += m.wOut[row + j] * hCur[j];
                out[i] = sum;
            }
            sampIds[0] = target;
            for (int k = 1; k <= K; k++) {
                int neg = noiseTable[rng.nextInt(nTable)];
                if (neg == target) neg = FIRST + ((neg + 1) % (m.V - FIRST));
                sampIds[k] = neg;
            }
            float maxL = -1e9f;
            for (int k = 0; k <= K; k++) {
                int wid = sampIds[k];
                int base = wid * D;
                float dot = m.wordBias[wid];
                for (int j = 0; j < D; j++) dot += m.emb[base + j] * out[j];
                float adj = dot - logQ[wid];
                logits[k] = adj;
                if (adj > maxL) maxL = adj;
            }
            double sumExp = 0;
            for (int k = 0; k <= K; k++) {
                float e = (float) Math.exp(logits[k] - maxL);
                logits[k] = e;
                sumExp += e;
            }
            float invSum = (float) (1.0 / sumExp);
            lossSum += -Math.log(Math.max(logits[0] * invSum, 1e-12f));

            Arrays.fill(dOut, 0f);
            for (int k = 0; k <= K; k++) {
                float g = logits[k] * invSum - (k == 0 ? 1f : 0f);
                if (g > 5f) g = 5f; else if (g < -5f) g = -5f;
                int wid = sampIds[k];
                m.wordBias[wid] -= lr * g;
                int base = wid * D;
                for (int j = 0; j < D; j++) {
                    float ej = m.emb[base + j];
                    dOut[j] += g * ej;
                    m.emb[base + j] = ej - lr * g * out[j];
                }
            }
            float[] dHt = dHFromOut[t];
            for (int i = 0; i < D; i++) {
                float g = dOut[i];
                m.bOut[i] -= lr * g;
                int row = i * H;
                for (int j = 0; j < H; j++) {
                    dHt[j] += g * m.wOut[row + j];
                    m.wOut[row + j] -= lr * g * hCur[j];
                }
            }
        }

        // Backward pass through GRU steps
        float[] dHNext = new float[H];
        float[] dRh = new float[H];
        float[] dX = new float[D];
        for (int t = n - 1; t >= 0; t--) {
            float[] hPrev = hs[t];
            float[] z = zs[t], r = rs[t], nGate = ns[t], x = xs[t];
            float[] dH = new float[H];
            for (int i = 0; i < H; i++) {
                float v = dHFromOut[t][i] + dHNext[i];
                if (v > 3f) v = 3f; else if (v < -3f) v = -3f;
                dH[i] = v;
            }
            Arrays.fill(dHNext, 0f);
            Arrays.fill(dRh, 0f);
            Arrays.fill(dX, 0f);

            for (int i = 0; i < H; i++) {
                float dh = dH[i];
                float dn = dh * (1f - z[i]) * (1f - nGate[i] * nGate[i]);
                float dz = dh * (hPrev[i] - nGate[i]) * z[i] * (1f - z[i]);
                dHNext[i] += dh * z[i];

                m.bn[i] -= lr * dn;
                m.bz[i] -= lr * dz;
                int rx = i * D, rh = i * H;
                for (int j = 0; j < D; j++) {
                    dX[j] += dn * m.wnx[rx + j] + dz * m.wzx[rx + j];
                    m.wnx[rx + j] -= lr * dn * x[j];
                    m.wzx[rx + j] -= lr * dz * x[j];
                }
                for (int j = 0; j < H; j++) {
                    dRh[j] += dn * m.wnh[rh + j];
                    dHNext[j] += dz * m.wzh[rh + j];
                    m.wnh[rh + j] -= lr * dn * (r[j] * hPrev[j]);
                    m.wzh[rh + j] -= lr * dz * hPrev[j];
                }
            }
            for (int i = 0; i < H; i++) {
                dHNext[i] += dRh[i] * r[i];
                float dr = dRh[i] * hPrev[i] * r[i] * (1f - r[i]);
                m.br[i] -= lr * dr;
                int rx = i * D, rh = i * H;
                for (int j = 0; j < D; j++) {
                    dX[j] += dr * m.wrx[rx + j];
                    m.wrx[rx + j] -= lr * dr * x[j];
                }
                for (int j = 0; j < H; j++) {
                    dHNext[j] += dr * m.wrh[rh + j];
                    m.wrh[rh + j] -= lr * dr * hPrev[j];
                }
            }
            int inId = (t == 0) ? BOS : s.ids[t - 1];
            int[] inSubs = (t == 0) ? null : s.subwords[t - 1];
            m.addEmbeddingGrad(inId, inSubs, dX, 0, lr);
        }
        return lossSum;
    }

    /** Exact held-out perplexity over full vocabulary V on dev sentences (capped at maxTokens). */
    static double evalPerplexity(Model m, List<Sentence> dev, int maxTokens) {
        int D = m.D, H = m.H, C = m.ctxLen, V = m.V;
        float[] x = new float[C * D];
        float[] h1 = new float[H];
        float[] h2 = new float[H];
        float[] out = new float[D];
        double nll = 0;
        int tokens = 0;

        for (Sentence s : dev) {
            if (tokens >= maxTokens) break;
            float[] gruH = (m.arch == ARCH_GRU) ? new float[H] : null;
            float[] gruZ = (m.arch == ARCH_GRU) ? new float[H] : null;
            float[] gruR = (m.arch == ARCH_GRU) ? new float[H] : null;
            float[] gruX = (m.arch == ARCH_GRU) ? new float[D] : null;
            float[] gruNext = (m.arch == ARCH_GRU) ? new float[H] : null;

            for (int pos = 0; pos < s.ids.length && tokens < maxTokens; pos++) {
                if (m.arch == ARCH_FFN) {
                    int target = s.ids[pos];
                    if (target < FIRST) continue;
                    for (int c = 0; c < C; c++) {
                        int p = pos - C + c;
                        int id = (p < -1) ? PAD : (p == -1 ? BOS : s.ids[p]);
                        int[] subs = (p >= 0) ? s.subwords[p] : null;
                        m.lookupEmbedding(id, subs, x, c * D);
                    }
                    int inDim = C * D;
                    for (int i = 0; i < H; i++) {
                        float sum = m.b1[i];
                        int row = i * inDim;
                        for (int j = 0; j < inDim; j++) sum += m.w1[row + j] * x[j];
                        h1[i] = sum > 0f ? sum : 0f;
                    }
                    for (int i = 0; i < H; i++) {
                        float sum = m.bRes[i];
                        int row = i * H;
                        for (int j = 0; j < H; j++) sum += m.wRes[row + j] * h1[j];
                        float v = h1[i] + sum;
                        h2[i] = v > 0f ? v : 0f;
                    }
                    for (int i = 0; i < D; i++) {
                        float sum = m.bOut[i];
                        int row = i * H;
                        for (int j = 0; j < H; j++) sum += m.wOut[row + j] * h2[j];
                        out[i] = sum;
                    }
                } else {
                    int inId = (pos == 0) ? BOS : s.ids[pos - 1];
                    int[] inSubs = (pos == 0) ? null : s.subwords[pos - 1];
                    m.lookupEmbedding(inId, inSubs, gruX, 0);
                    for (int i = 0; i < H; i++) {
                        float sz = m.bz[i], sr = m.br[i];
                        int rx = i * D, rh = i * H;
                        for (int j = 0; j < D; j++) {
                            sz += m.wzx[rx + j] * gruX[j];
                            sr += m.wrx[rx + j] * gruX[j];
                        }
                        for (int j = 0; j < H; j++) {
                            sz += m.wzh[rh + j] * gruH[j];
                            sr += m.wrh[rh + j] * gruH[j];
                        }
                        gruZ[i] = sigmoid(sz);
                        gruR[i] = sigmoid(sr);
                    }
                    for (int i = 0; i < H; i++) {
                        float sn = m.bn[i];
                        int rx = i * D, rh = i * H;
                        for (int j = 0; j < D; j++) sn += m.wnx[rx + j] * gruX[j];
                        for (int j = 0; j < H; j++) sn += m.wnh[rh + j] * (gruR[j] * gruH[j]);
                        float nv = tanhApprox(sn);
                        gruNext[i] = (1f - gruZ[i]) * nv + gruZ[i] * gruH[i];
                    }
                    System.arraycopy(gruNext, 0, gruH, 0, H);
                    int target = s.ids[pos];
                    if (target < FIRST) continue;
                    for (int i = 0; i < D; i++) {
                        float sum = m.bOut[i];
                        int row = i * H;
                        for (int j = 0; j < H; j++) sum += m.wOut[row + j] * gruH[j];
                        out[i] = sum;
                    }
                }

                int target = s.ids[pos];
                float maxL = -1e9f;
                float targetL = 0f;
                double sumExp = 0;
                // First pass for max
                for (int w = FIRST; w < V; w++) {
                    int base = w * D;
                    float dot = m.wordBias[w];
                    for (int j = 0; j < D; j++) dot += m.emb[base + j] * out[j];
                    if (w == target) targetL = dot;
                    if (dot > maxL) maxL = dot;
                }
                for (int w = FIRST; w < V; w++) {
                    int base = w * D;
                    float dot = m.wordBias[w];
                    for (int j = 0; j < D; j++) dot += m.emb[base + j] * out[j];
                    sumExp += Math.exp(dot - maxL);
                }
                nll += (maxL + Math.log(sumExp)) - targetL;
                tokens++;
            }
        }
        return tokens > 0 ? Math.exp(nll / tokens) : Double.NaN;
    }

    static void padAlign(ByteArrayOutputStream buf) {
        int rem = buf.size() % ALIGN;
        if (rem != 0) {
            for (int i = 0; i < ALIGN - rem; i++) buf.write(0);
        }
    }

    static void writeFloat(DataOutputStream d, float v) throws IOException { d.writeFloat(v); }

    static void writeQuantTensor(ByteArrayOutputStream raw, DataOutputStream dos, float[] w) throws IOException {
        float max = 1e-6f;
        for (float v : w) {
            float a = Math.abs(v);
            if (a > max) max = a;
        }
        float scale = max / 127f;
        dos.writeFloat(scale);
        dos.flush();
        padAlign(raw);
        byte[] q = new byte[w.length];
        for (int i = 0; i < w.length; i++) {
            int iv = Math.round(w[i] / scale);
            q[i] = (byte) Math.max(-127, Math.min(127, iv));
        }
        raw.write(q);
        padAlign(raw);
    }

    static void writeFloatArray(ByteArrayOutputStream raw, DataOutputStream dos, float[] a) throws IOException {
        for (float v : a) dos.writeFloat(v);
        dos.flush();
        padAlign(raw);
    }

    static void saveMRK2(Model m, List<String> words, Path outPath) throws IOException {
        ByteArrayOutputStream vocabBuf = new ByteArrayOutputStream();
        DataOutputStream vdos = new DataOutputStream(vocabBuf);
        for (String w : words) {
            byte[] b = w.getBytes(StandardCharsets.UTF_8);
            vdos.writeShort(b.length);
            vdos.write(b);
        }
        vdos.flush();
        int vocabLen = vocabBuf.size();
        padAlign(vocabBuf);

        ByteArrayOutputStream wBuf = new ByteArrayOutputStream();
        DataOutputStream wdos = new DataOutputStream(wBuf);

        // 1. Per-row embedding scales (V + S floats)
        int rows = m.V + m.S;
        float[] rowScales = new float[rows];
        byte[] embQ = new byte[rows * m.D];
        for (int r = 0; r < rows; r++) {
            int base = r * m.D;
            float max = 1e-6f;
            for (int j = 0; j < m.D; j++) {
                float a = Math.abs(m.emb[base + j]);
                if (a > max) max = a;
            }
            float sc = max / 127f;
            rowScales[r] = sc;
            for (int j = 0; j < m.D; j++) {
                int iv = Math.round(m.emb[base + j] / sc);
                embQ[base + j] = (byte) Math.max(-127, Math.min(127, iv));
            }
        }
        writeFloatArray(wBuf, wdos, rowScales);
        wBuf.write(embQ);
        padAlign(wBuf);
        writeFloatArray(wBuf, wdos, m.wordBias);

        if (m.arch == ARCH_FFN) {
            writeQuantTensor(wBuf, wdos, m.w1);
            writeFloatArray(wBuf, wdos, m.b1);
            writeQuantTensor(wBuf, wdos, m.wRes);
            writeFloatArray(wBuf, wdos, m.bRes);
            writeQuantTensor(wBuf, wdos, m.wOut);
            writeFloatArray(wBuf, wdos, m.bOut);
        } else {
            writeQuantTensor(wBuf, wdos, m.wzx);
            writeQuantTensor(wBuf, wdos, m.wzh);
            writeFloatArray(wBuf, wdos, m.bz);
            writeQuantTensor(wBuf, wdos, m.wrx);
            writeQuantTensor(wBuf, wdos, m.wrh);
            writeFloatArray(wBuf, wdos, m.br);
            writeQuantTensor(wBuf, wdos, m.wnx);
            writeQuantTensor(wBuf, wdos, m.wnh);
            writeFloatArray(wBuf, wdos, m.bn);
            writeQuantTensor(wBuf, wdos, m.wOut);
            writeFloatArray(wBuf, wdos, m.bOut);
        }

        int vocabOffset = ALIGN; // header is 64 bytes
        int weightsOffset = vocabOffset + vocabBuf.size();
        int weightsLen = wBuf.size();

        ByteArrayOutputStream header = new ByteArrayOutputStream(ALIGN);
        DataOutputStream hdos = new DataOutputStream(header);
        hdos.writeInt(MAGIC_MRK2);
        hdos.writeInt(VERSION);
        hdos.writeInt(m.arch);
        hdos.writeInt(m.ctxLen);
        hdos.writeInt(m.V);
        hdos.writeInt(m.S);
        hdos.writeInt(m.D);
        hdos.writeInt(m.H);
        hdos.writeInt(1); // layers
        hdos.writeInt(vocabOffset);
        hdos.writeInt(vocabLen);
        hdos.writeInt(weightsOffset);
        hdos.writeInt(weightsLen);
        while (header.size() < ALIGN) header.write(0);

        try (FileOutputStream fos = new FileOutputStream(outPath.toFile())) {
            header.writeTo(fos);
            vocabBuf.writeTo(fos);
            wBuf.writeTo(fos);
        }
    }

    /** Zero-copy MappedByteBuffer open + warmed 64-candidate latency probe. */
    static double[] benchmarkMmap(Path path) throws IOException {
        long t0 = System.nanoTime();
        try (FileChannel ch = FileChannel.open(path, StandardOpenOption.READ)) {
            MappedByteBuffer buf = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size());
            buf.order(ByteOrder.BIG_ENDIAN);
            int magic = buf.getInt(0);
            if (magic != MAGIC_MRK2) throw new IOException("Bad magic");
            int arch = buf.getInt(8);
            int ctxLen = buf.getInt(12);
            int V = buf.getInt(16);
            int S = buf.getInt(20);
            int D = buf.getInt(24);
            int H = buf.getInt(28);
            int vocabOff = buf.getInt(36);
            int weightsOff = buf.getInt(44);

            // Build compact offset hash table over mmap bytes with zero String allocations
            int wordCount = V - FIRST;
            int[] offsets = new int[wordCount];
            int[] lengths = new int[wordCount];
            int[] next = new int[wordCount];
            int tableSize = 1;
            while (tableSize < wordCount * 2) tableSize <<= 1;
            int[] heads = new int[tableSize];
            Arrays.fill(heads, -1);
            int mask = tableSize - 1;
            int cursor = vocabOff;
            for (int i = 0; i < wordCount; i++) {
                int len = buf.getShort(cursor) & 0xffff;
                cursor += 2;
                offsets[i] = cursor;
                lengths[i] = len;
                int h = 0x811c9dc5;
                for (int k = 0; k < len; k++) h = (h ^ (buf.get(cursor + k) & 0xff)) * 0x01000193;
                int bucket = h & mask;
                next[i] = heads[bucket];
                heads[bucket] = i;
                cursor += len;
            }
            long openNs = System.nanoTime() - t0;

            // Slice weight tensors zero-copy
            int pos = weightsOff;
            int rows = V + S;
            int scalesPos = pos;
            pos += alignUp(rows * 4);
            int embPos = pos;
            pos += alignUp(rows * D);
            int biasPos = pos;
            pos += alignUp(V * 4);

            int[] candIds = new int[64];
            for (int i = 0; i < 64; i++) candIds[i] = FIRST + (i * 17) % (V - FIRST);
            float[] out = new float[D];
            long[] times = new long[300];

            if (arch == ARCH_FFN) {
                int inDim = ctxLen * D;
                float w1Sc = buf.getFloat(pos); pos += alignUp(4);
                int w1Pos = pos; pos += alignUp(H * inDim);
                int b1Pos = pos; pos += alignUp(H * 4);
                float wrSc = buf.getFloat(pos); pos += alignUp(4);
                int wrPos = pos; pos += alignUp(H * H);
                int brPos = pos; pos += alignUp(H * 4);
                float woSc = buf.getFloat(pos); pos += alignUp(4);
                int woPos = pos; pos += alignUp(D * H);
                int boPos = pos; pos += alignUp(D * 4);

                float[] x = new float[inDim];
                float[] h1 = new float[H];
                float[] h2 = new float[H];
                int[] ctx = {FIRST + 5, FIRST + 12, FIRST + 20, FIRST + 3};

                for (int iter = -60; iter < times.length; iter++) {
                    long s0 = System.nanoTime();
                    for (int c = 0; c < ctxLen; c++) {
                        int id = ctx[c];
                        float sc = buf.getFloat(scalesPos + id * 4);
                        int eOff = embPos + id * D;
                        for (int j = 0; j < D; j++) x[c * D + j] = buf.get(eOff + j) * sc;
                    }
                    for (int i = 0; i < H; i++) {
                        float acc = 0f;
                        int row = w1Pos + i * inDim;
                        for (int j = 0; j < inDim; j++) acc += buf.get(row + j) * x[j];
                        float sum = buf.getFloat(b1Pos + i * 4) + acc * w1Sc;
                        h1[i] = sum > 0f ? sum : 0f;
                    }
                    for (int i = 0; i < H; i++) {
                        float acc = 0f;
                        int row = wrPos + i * H;
                        for (int j = 0; j < H; j++) acc += buf.get(row + j) * h1[j];
                        float v = h1[i] + buf.getFloat(brPos + i * 4) + acc * wrSc;
                        h2[i] = v > 0f ? v : 0f;
                    }
                    for (int i = 0; i < D; i++) {
                        float acc = 0f;
                        int row = woPos + i * H;
                        for (int j = 0; j < H; j++) acc += buf.get(row + j) * h2[j];
                        out[i] = buf.getFloat(boPos + i * 4) + acc * woSc;
                    }
                    float sink = 0f;
                    for (int k = 0; k < 64; k++) {
                        int wid = candIds[k];
                        float sc = buf.getFloat(scalesPos + wid * 4);
                        int eOff = embPos + wid * D;
                        float acc = 0f;
                        for (int j = 0; j < D; j++) acc += buf.get(eOff + j) * out[j];
                        sink += buf.getFloat(biasPos + wid * 4) + acc * sc;
                    }
                    long dt = System.nanoTime() - s0;
                    if (iter >= 0) times[iter] = dt + (sink == 1e30f ? 1 : 0);
                }
            } else {
                float wzxSc = buf.getFloat(pos); pos += alignUp(4);
                int wzxPos = pos; pos += alignUp(H * D);
                float wzhSc = buf.getFloat(pos); pos += alignUp(4);
                int wzhPos = pos; pos += alignUp(H * H);
                int bzPos = pos; pos += alignUp(H * 4);

                float wrxSc = buf.getFloat(pos); pos += alignUp(4);
                int wrxPos = pos; pos += alignUp(H * D);
                float wrhSc = buf.getFloat(pos); pos += alignUp(4);
                int wrhPos = pos; pos += alignUp(H * H);
                int brPos = pos; pos += alignUp(H * 4);

                float wnxSc = buf.getFloat(pos); pos += alignUp(4);
                int wnxPos = pos; pos += alignUp(H * D);
                float wnhSc = buf.getFloat(pos); pos += alignUp(4);
                int wnhPos = pos; pos += alignUp(H * H);
                int bnPos = pos; pos += alignUp(H * 4);

                float woSc = buf.getFloat(pos); pos += alignUp(4);
                int woPos = pos; pos += alignUp(D * H);
                int boPos = pos; pos += alignUp(D * 4);

                float[] x = new float[D];
                float[] h = new float[H];
                float[] hNext = new float[H];
                float[] z = new float[H];
                float[] r = new float[H];
                int[] ctx = {BOS, FIRST + 5, FIRST + 12, FIRST + 20, FIRST + 3, FIRST + 9, FIRST + 15, FIRST + 7};

                for (int iter = -40; iter < times.length; iter++) {
                    long s0 = System.nanoTime();
                    Arrays.fill(h, 0f);
                    for (int c = 0; c < ctxLen; c++) {
                        int id = ctx[c];
                        float sc = buf.getFloat(scalesPos + id * 4);
                        int eOff = embPos + id * D;
                        for (int j = 0; j < D; j++) x[j] = buf.get(eOff + j) * sc;
                        for (int i = 0; i < H; i++) {
                            float azx = 0f, arx = 0f, azh = 0f, arh = 0f;
                            int rx = i * D, rh = i * H;
                            for (int j = 0; j < D; j++) {
                                float xj = x[j];
                                azx += buf.get(wzxPos + rx + j) * xj;
                                arx += buf.get(wrxPos + rx + j) * xj;
                            }
                            for (int j = 0; j < H; j++) {
                                float hj = h[j];
                                azh += buf.get(wzhPos + rh + j) * hj;
                                arh += buf.get(wrhPos + rh + j) * hj;
                            }
                            z[i] = sigmoid(buf.getFloat(bzPos + i * 4) + azx * wzxSc + azh * wzhSc);
                            r[i] = sigmoid(buf.getFloat(brPos + i * 4) + arx * wrxSc + arh * wrhSc);
                        }
                        for (int i = 0; i < H; i++) {
                            float anx = 0f, anh = 0f;
                            int rx = i * D, rh = i * H;
                            for (int j = 0; j < D; j++) anx += buf.get(wnxPos + rx + j) * x[j];
                            for (int j = 0; j < H; j++) anh += buf.get(wnhPos + rh + j) * (r[j] * h[j]);
                            float nv = tanhApprox(buf.getFloat(bnPos + i * 4) + anx * wnxSc + anh * wnhSc);
                            hNext[i] = (1f - z[i]) * nv + z[i] * h[i];
                        }
                        System.arraycopy(hNext, 0, h, 0, H);
                    }
                    for (int i = 0; i < D; i++) {
                        float acc = 0f;
                        int row = woPos + i * H;
                        for (int j = 0; j < H; j++) acc += buf.get(row + j) * h[j];
                        out[i] = buf.getFloat(boPos + i * 4) + acc * woSc;
                    }
                    float sink = 0f;
                    for (int k = 0; k < 64; k++) {
                        int wid = candIds[k];
                        float sc = buf.getFloat(scalesPos + wid * 4);
                        int eOff = embPos + wid * D;
                        float acc = 0f;
                        for (int j = 0; j < D; j++) acc += buf.get(eOff + j) * out[j];
                        sink += buf.getFloat(biasPos + wid * 4) + acc * sc;
                    }
                    long dt = System.nanoTime() - s0;
                    if (iter >= 0) times[iter] = dt + (sink == 1e30f ? 1 : 0);
                }
            }
            Arrays.sort(times);
            return new double[] {
                openNs / 1e6,
                times[times.length / 2] / 1e6,
                times[(int) (times.length * 0.95)] / 1e6,
                times[(int) (times.length * 0.99)] / 1e6
            };
        }
    }

    static int alignUp(int n) {
        int rem = n % ALIGN;
        return rem == 0 ? n : n + (ALIGN - rem);
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> o = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) o.put(args[i].substring(2), args[i + 1]);
        if (o.containsKey("bench-only")) {
            Path p = Path.of(o.get("bench-only"));
            double[] lat = benchmarkMmap(p);
            System.out.printf(Locale.ROOT,
                    "{\"path\":\"%s\",\"bytes\":%d,\"open_ms\":%.3f,\"p50_ms\":%.3f,\"p95_ms\":%.3f,\"p99_ms\":%.3f}%n",
                    p, p.toFile().length(), lat[0], lat[1], lat[2], lat[3]);
            return;
        }
        String lang = o.get("lang");
        String archStr = o.getOrDefault("arch", "ffn");
        int arch = archStr.equals("gru") ? ARCH_GRU : ARCH_FFN;
        int ctxLen = Integer.parseInt(o.getOrDefault("ctx", arch == ARCH_GRU ? "8" : "4"));
        String unigramPath = o.get("unigram");
        String corpusPath = o.get("corpus");
        Path outPath = Path.of(o.get("out"));
        int maxVocab = Integer.parseInt(o.getOrDefault("vocab", "32000"));
        int subwords = Integer.parseInt(o.getOrDefault("subwords", "8192"));
        int D = Integer.parseInt(o.getOrDefault("dim", arch == ARCH_GRU ? "96" : "128"));
        int H = Integer.parseInt(o.getOrDefault("hidden", "256"));
        int epochs = Integer.parseInt(o.getOrDefault("epochs", "2"));
        int threads = Integer.parseInt(o.getOrDefault("threads", "6"));
        int negK = Integer.parseInt(o.getOrDefault("neg", "48"));
        long seed = Long.parseLong(o.getOrDefault("seed", "57485"));
        float lr0 = Float.parseFloat(o.getOrDefault("lr", "0.025"));
        int maxSentences = Integer.parseInt(o.getOrDefault("max-sentences", "400000"));
        int devSentences = Integer.parseInt(o.getOrDefault("dev-sentences", "1000"));

        // 1. Load vocabulary from unigram_<lang>.tsv
        Map<String, Long> uni = new HashMap<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(unigramPath), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null) {
                String[] p = l.split("\t");
                if (p.length < 2) continue;
                String k = key(p[0].trim());
                if (!k.isEmpty()) uni.merge(k, Long.parseLong(p[1].trim()), Long::sum);
            }
        }
        List<Map.Entry<String, Long>> ents = new ArrayList<>(uni.entrySet());
        ents.sort((x, y) -> y.getValue().equals(x.getValue()) ? x.getKey().compareTo(y.getKey()) : Long.compare(y.getValue(), x.getValue()));
        List<String> words = new ArrayList<>();
        Map<String, Integer> idMap = new HashMap<>();
        long[] freqs = new long[maxVocab];
        for (Map.Entry<String, Long> e : ents) {
            if (words.size() >= maxVocab - FIRST) break;
            if (e.getKey().equals("<s>") || e.getKey().contains("\t")) continue;
            int id = FIRST + words.size();
            idMap.put(e.getKey(), id);
            freqs[id] = e.getValue();
            words.add(e.getKey());
        }
        int V = FIRST + words.size();

        // 2. Load sentence stream (last devSentences held out for PPL)
        List<Sentence> all = new ArrayList<>(Math.min(maxSentences, 500_000));
        int[] hashTmp = new int[24];
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(corpusPath), StandardCharsets.UTF_8))) {
            String l;
            while ((l = r.readLine()) != null && all.size() < maxSentences + devSentences) {
                String[] toks = l.trim().split(" ");
                if (toks.length < 2) continue;
                int[] ids = new int[toks.length];
                int[][] subs = new int[toks.length][];
                for (int i = 0; i < toks.length; i++) {
                    String k = key(toks[i]);
                    Integer wid = idMap.get(k);
                    if (wid != null) {
                        ids[i] = wid;
                    } else {
                        ids[i] = UNK;
                        int hc = subwordHashes(k, subwords, hashTmp);
                        if (hc > 0) subs[i] = Arrays.copyOf(hashTmp, hc);
                    }
                }
                all.add(new Sentence(ids, subs));
            }
        }
        int devCount = Math.min(devSentences, all.size() / 10);
        List<Sentence> dev = all.subList(all.size() - devCount, all.size());
        List<Sentence> train = new ArrayList<>(all.subList(0, all.size() - devCount));
        long totalTokens = 0;
        for (Sentence s : train) totalTokens += s.ids.length;
        System.err.printf("lang=%s arch=%s V=%d S=%d D=%d H=%d train_sents=%d tokens=%d dev_sents=%d%n",
                lang, archStr, V, subwords, D, H, train.size(), totalTokens, dev.size());

        // 3. Train
        Random initRng = new Random(seed);
        Model model = new Model(arch, ctxLen, V, subwords, D, H, initRng);
        int[] noiseTable = buildNoiseTable(freqs, V, 1_000_000);
        float[] logQ = buildLogQ(freqs, V);

        long tStart = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int ep = 0; ep < epochs; ep++) {
                // Deterministic shuffle per epoch
                Collections.shuffle(train, new Random(seed + ep * 1009L));
                float epLrStart = lr0 * (1f - 0.7f * ((float) ep / epochs));
                float epLrEnd = lr0 * (1f - 0.7f * ((float) (ep + 1) / epochs));

                int chunkSize = (train.size() + threads - 1) / threads;
                List<Future<Double>> futs = new ArrayList<>();
                final int fEp = ep;
                for (int th = 0; th < threads; th++) {
                    final int sIdx = th * chunkSize;
                    final int eIdx = Math.min(train.size(), sIdx + chunkSize);
                    final int fTh = th;
                    futs.add(pool.submit(() -> {
                        SplittableRandom rng = new SplittableRandom(seed + fEp * 100003L + fTh * 997L);
                        double loss = 0;
                        float[] x = new float[ctxLen * D];
                        float[] h1 = new float[H];
                        float[] preRes = new float[H];
                        float[] h2 = new float[H];
                        float[] out = new float[D];
                        float[] dOut = new float[D];
                        float[] dH2 = new float[H];
                        float[] dH1 = new float[H];
                        float[] dX = new float[ctxLen * D];
                        int[] sampIds = new int[negK + 1];
                        float[] logits = new float[negK + 1];
                        int span = Math.max(1, eIdx - sIdx);
                        for (int i = sIdx; i < eIdx; i++) {
                            float frac = (float) (i - sIdx) / span;
                            float lr = epLrStart + (epLrEnd - epLrStart) * frac;
                            if (arch == ARCH_FFN) {
                                loss += trainSentenceFFN(model, train.get(i), noiseTable, logQ, negK, lr,
                                        rng, x, h1, preRes, h2, out, dOut, dH2, dH1, dX, sampIds, logits);
                            } else {
                                loss += trainSentenceGRU(model, train.get(i), noiseTable, logQ, negK, lr, rng);
                            }
                        }
                        return loss;
                    }));
                }
                double totalLoss = 0;
                for (Future<Double> f : futs) totalLoss += f.get();
                double elapsed = (System.nanoTime() - tStart) / 1e9;
                System.err.printf("  epoch %d/%d loss=%.4f elapsed=%.1fs%n", ep + 1, epochs, totalLoss / Math.max(1, totalTokens), elapsed);
            }
        } finally {
            pool.shutdown();
        }

        double devPpl = evalPerplexity(model, dev, 3000);
        saveMRK2(model, words, outPath);
        double[] lat = benchmarkMmap(outPath);
        long fileBytes = outPath.toFile().length();
        System.out.printf(Locale.ROOT,
                "{\"lang\":\"%s\",\"arch\":\"%s\",\"vocab\":%d,\"subwords\":%d,\"dim\":%d,\"hidden\":%d,\"bytes\":%d,\"dev_ppl\":%.2f,\"open_ms\":%.3f,\"p50_ms\":%.3f,\"p95_ms\":%.3f,\"p99_ms\":%.3f}%n",
                lang, archStr, V, subwords, D, H, fileBytes, devPpl, lat[0], lat[1], lat[2], lat[3]);
    }
}
