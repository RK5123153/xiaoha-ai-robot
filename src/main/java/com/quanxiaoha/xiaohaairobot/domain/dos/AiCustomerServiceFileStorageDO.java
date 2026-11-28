package com.quanxiaoha.xiaohaairobot.domain.dos;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 文件上传会话 DO —— 对应表 {@code t_ai_customer_service_file_storage}。
 *
 * <p>⚠️ <b>这张表记的是「一次上传」,不是「一个文件」</b>:同一个文件可以有多条会话
 * (传了又删、又重传),而知识库里最终只留一条文件记录
 * (见 {@link AiCustomerServiceMdStorageDO},会话通过 {@code md_storage_id} 指向它)。
 *
 * <p>它管的是<b>大文件分片上传</b>的三件事:
 * <ol>
 *   <li><b>秒传</b>:前端先拿文件 MD5 来查这张表 + 知识库文件表,判断内容是不是已经在库里了;</li>
 *   <li><b>断点续传</b>:分片传到一半断了,靠 {@code total_chunks} / {@code uploaded_chunks}
 *       和 {@code t_file_chunk_info} 里已落的分片,告诉前端「哪几片已经传过了」;</li>
 *   <li><b>合并</b>:分片传齐后合并成完整文件,登记进知识库,再触发向量化。</li>
 * </ol>
 *
 * <p>⚠️ <b>时间字段用 {@link Instant} 而不是 {@code LocalDateTime}</b>:表里的列是
 * {@code timestamptz}(带时区),pgjdbc 明确拒绝把它转成 {@code LocalDateTime} ——
 * 那个转换会悄悄丢掉时区,时间可能差 8 小时。理由同 {@link AiCustomerServiceMdStorageDO}。
 *
 * <p>⚠️ <b>{@code deleted} 是软删标记,但没有用 {@code @TableLogic} 注解</b>:
 * MyBatis Plus 的逻辑删除会把删除值当 String 参数拼进 SQL,PostgreSQL 的 {@code boolean}
 * 列会直接报「operator does not exist: boolean = character varying」。理由同 {@link ChatDO}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_ai_customer_service_file_storage")
public class AiCustomerServiceFileStorageDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 上传会话 ID(服务端生成的 UUID)—— 前端拿着它回传,就能锁定「是哪一次上传」。
     *
     * <p>⚠️ <b>为什么不用 MD5 当会话标识</b>:同一个文件可以传好几次(传到不同的知识库、
     * 上一次传失败了重传),MD5 相同但会话不同。用独立的 {@code upload_id} 才能把
     * 「哪几片属于哪一次上传」说清楚(分片表里也存了它)。
     */
    private String uploadId;

    /** 原始文件名(只作展示,不是磁盘上的名字) */
    private String fileName;

    /**
     * 文件内容的 MD5(十六进制,32 位)—— 秒传 / 断点续传的<b>唯一依据</b>。
     *
     * <p>⚠️ <b>为什么是 MD5 而不是 SHA-256</b>:知识库文件表用的是 SHA-256
     * (服务端算的),这里是<b>前端</b>算的 —— 浏览器里算 SHA-256 比算 MD5 慢得多
     * (大文件更是差着好几倍),而 MD5 用在这里只是「判断是不是同一个文件」,
     * 不承担防篡改的职责(真正的完整性由合并时服务端重算的 SHA-256 把关)。
     */
    private String fileMd5;

    /** 扩展名(不含点,比如 {@code md}) */
    private String fileExt;

    /** 合并后的文件路径 —— <b>相对存储根目录</b>的路径(换机器只要改配置) */
    private String filePath;

    /** 文件总大小(字节) */
    private Long fileSize;

    /** 每个分片的大小(字节)—— 合并时用来核对总大小 */
    private Long chunkSize;

    /** 总分片数 */
    private Integer totalChunks;

    /** 已上传成功的分片数 */
    private Integer uploadedChunks;

    /** 处理状态:0上传中 1待处理 2向量化中 3已完成 4失败(见 {@code AiCustomerServiceFileStatusEnum}) */
    private Integer status;

    /** 所属知识库 ID —— null 表示默认知识库 */
    private Long kbId;

    /** 上传人(本项目还没接鉴权,一律留 null) */
    private Long userId;

    /** 合并后登记进知识库的文件 ID(还没合并时是 null)—— 见 {@code t_ai_customer_service_md_storage} */
    private Long mdStorageId;

    /** 备注 */
    private String remark;

    /** 处理失败时的错误原因 */
    private String errorMsg;

    /**
     * 会话过期时间(默认「创建时间 + 24 小时」)—— 过期后这个会话不再参与秒传/续传。
     *
     * <p>⚠️ <b>过期不等于删除</b>:磁盘上的分片文件要靠清理任务回收(还没实现),
     * 但这个时间点一到,「文件检查」接口就不再把它当成可续传的会话 ——
     * 否则前端会拿着一个分片已经被清掉的会话去续传,续到一半才发现传不上去。
     */
    private Instant expireTime;

    /** 软删标记:true = 已删除,查询时要带上 {@code deleted = false} */
    private Boolean deleted;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP —— <b>插入时别自己填</b>) */
    private Instant createTime;

    /** 更新时间(数据库默认值 CURRENT_TIMESTAMP + 触发器自动维护) */
    private Instant updateTime;
}
