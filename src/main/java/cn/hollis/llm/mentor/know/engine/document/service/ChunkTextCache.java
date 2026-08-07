package cn.hollis.llm.mentor.know.engine.document.service;

import cn.hollis.llm.mentor.know.engine.document.entity.KnowledgeSegment;
import cn.hollis.llm.mentor.know.engine.document.mapper.KnowledgeSegmentMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 父分段文本三级缓存：Caffeine(L1) → Redis(L2) → MySQL(L3)
 * <p>
 * 背景：父子分段检索时，命中子分段需要回溯父分段完整文本（{@code PARENT_CHUNK_ID}）。
 * 一个父分段对应多个子分段，单次检索可能回溯同一父分段多次；热门文档的父分段
 * 还会被不同用户跨请求反复回溯——属于典型的"同请求 N 次 + 跨请求热点"场景。
 * <p>
 * 设计要点：
 * <ol>
 *   <li>L1 用 Caffeine 而非 HashMap：有界（maximumSize）防内存膨胀；
 *       W-TinyLFU 淘汰策略抗热点突变；线程安全；自带命中率统计。</li>
 *   <li>L1 设 60s 短 TTL 而非无限期：父分段被编辑时 {@link #evict(String)} 只保证
 *       本实例即时失效，其他实例靠 TTL 自然过期，接受秒级最终一致。</li>
 *   <li>L2 Redis 30s TTL，查不到也缓存空值：双层防缓存穿透（击穿），
 *       避免恶意/重复 chunkId 打穿数据库。</li>
 *   <li>L3 MySQL 兜底，命中后逐级回填 L2/L1。</li>
 * </ol>
 *
 * @author Hollis
 */
@Slf4j
@Component
public class ChunkTextCache {

    /**
     * Redis 层 TTL
     */
    private static final long REDIS_TTL_SECONDS = 30;

    /**
     * L1：进程内 Caffeine 缓存
     * <ul>
     *   <li>maximumSize(10_000)：有界，父分段文本不会撑爆堆内存</li>
     *   <li>expireAfterWrite(60s)：短 TTL，多实例靠 TTL 最终一致</li>
     *   <li>recordStats()：暴露命中率，可接入监控</li>
     * </ul>
     */
    private final Cache<String, String> l1 = Caffeine.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(60, TimeUnit.SECONDS)
            .recordStats()
            .build();

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private KnowledgeSegmentMapper knowledgeSegmentMapper;

    /**
     * 按 chunkId 获取分段文本（L1 → L2 → L3 逐级查询，命中逐级回填）
     *
     * @param chunkId 分段 ID（雪花 ID）
     * @return 分段文本；不存在返回 null
     */
    public String get(String chunkId) {
        // L1：进程内 Caffeine 命中
        String cached = l1.getIfPresent(chunkId);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }

        // L2：Redis（30s TTL，空值缓存防击穿）
        cached = stringRedisTemplate.opsForValue().get(chunkId);
        if (cached != null) {
            l1.put(chunkId, cached);
            return cached.isEmpty() ? null : cached;
        }

        // L3：MySQL 兜底
        QueryWrapper<KnowledgeSegment> queryWrapper = new QueryWrapper<>();
        queryWrapper.eq("chunk_id", chunkId);
        KnowledgeSegment segment = knowledgeSegmentMapper.selectOne(queryWrapper);

        if (segment != null) {
            // 回填 L2 + L1
            stringRedisTemplate.opsForValue().set(chunkId, segment.getText(), REDIS_TTL_SECONDS, TimeUnit.SECONDS);
            l1.put(chunkId, segment.getText());
            return segment.getText();
        }

        // 查不到也缓存空值（Redis + Caffeine 双层），避免缓存穿透
        stringRedisTemplate.opsForValue().set(chunkId, "", REDIS_TTL_SECONDS, TimeUnit.SECONDS);
        l1.put(chunkId, "");
        return null;
    }

    /**
     * 父分段内容变更时逐级失效缓存
     * <p>
     * 本实例 L1 立即失效；Redis 删除后其他实例靠 60s TTL 最终一致。
     *
     * @param chunkId 分段 ID
     */
    public void evict(String chunkId) {
        l1.invalidate(chunkId);
        stringRedisTemplate.delete(chunkId);
    }

    /**
     * L1 缓存命中率（0.0 - 1.0），可接入监控或日志
     */
    public double l1HitRate() {
        return l1.stats().hitRate();
    }
}
