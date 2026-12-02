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
 * AI 客服知识库问答文件 DO —— 对应表 {@code t_ai_customer_service_md_storage}。
 *
 * <p>这张表记的是「运营上传了哪些问答文件」,文件本身在磁盘上(路径见 {@code filePath});
 * 文件切出来的向量在 {@code t_vector_store},靠元数据里的 {@code mdStorageId} 关联。
 *
 * <p>⚠️ <b>表名里的「md」是「只支持 Markdown」时代留下的</b>:现在知识库也收
 * PDF / Word / TXT(见 {@code KnowledgeFileType})。表名、配置项
 * ({@code app.customer-service.md-storage-path})都没改 —— 改名要连着数据和配置一起迁,
 * 不值当。<b>字段含义以这里的注释为准</b>。
 *
 * <p>⚠️ <b>向量没有外键级联</b>:{@code t_vector_store} 是框架(PGvector)建的表,
 * 挂不上我们这张表的外键 —— 删文件时得应用侧自己把向量清掉
 * (见 {@code CustomerServiceImpl#deleteFile})。
 *
 * <p>⚠️ <b>时间字段用 {@link Instant} 而不是 {@code LocalDateTime}</b>:表里的列是
 * {@code timestamptz}(带时区),pgjdbc 明确拒绝把它转成 {@code LocalDateTime}
 * (报 "Cannot convert the column of type TIMESTAMPTZ to requested type
 * java.time.LocalDateTime")—— 那个转换会悄悄丢掉时区,时间可能差 8 小时。
 * 详见 {@link ChatDO} 里同一段说明。
 *
 * <p>⚠️ <b>{@code deleted} 是软删标记,但没有用 {@code @TableLogic} 注解</b>:
 * MyBatis Plus 的逻辑删除会把删除值当 String 参数拼进 SQL,PostgreSQL 的 {@code boolean}
 * 列会直接报「operator does not exist: boolean = character varying」。
 * 所以这里一律手写 SQL,查询条件显式带上 {@code deleted = false}。理由同 {@link ChatDO}。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("t_ai_customer_service_md_storage")
public class AiCustomerServiceMdStorageDO {

    /** 主键,数据库自增 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 运营上传时的原始文件名(比如「常见问题.md」)—— 只作展示,不是磁盘上的名字 */
    private String originalFileName;

    /**
     * 新命名文件名(磁盘上的 basename)—— 服务端生成的 UUID,不带用户输入的任何字符。
     *
     * <p>⚠️ <b>不把原始文件名拼进来</b>:原始文件名是用户可控的,可能带 {@code ../} 或路径分隔符,
     * 拼进落盘路径就是路径穿越漏洞。原始名字记在 {@code originalFileName} 列里就够了。
     */
    private String newFileName;

    /**
     * 文件存储路径 —— <b>相对存储根目录</b>的路径(比如 {@code 2025/11/<uuid>.md})。
     *
     * <p>⚠️ 存相对路径而不是绝对路径:根目录配在 yml 里(换机器、换部署目录时只要改配置),
     * 库里存的路径不用跟着改。绝对路径写死在库里,换台机器就全找不到了。
     */
    private String filePath;

    /** 文件大小(字节) */
    private Long fileSize;

    /**
     * 文件内容的 SHA-256(十六进制)—— 用于重复上传检测。
     *
     * <p>⚠️ 按<b>内容</b>判重而不是按文件名:同一个文件改个名再传一遍,内容一样,
     * 向量化会重复一遍(embedding 接口白花钱,检索结果里也会出现重复内容)。
     */
    private String fileHash;

    /**
     * 文件内容的 MD5(十六进制,32 位)—— 秒传 / 断点续传用。
     *
     * <p>⚠️ <b>和 {@code fileHash} 是两码事,别混</b>:{@code fileHash} 是 SHA-256、
     * 服务端算的、用来判重;{@code fileMd5} 是 MD5、<b>前端</b>算的、用来做「文件检查」
     * (秒传/断点续传)。浏览器里算 MD5 比算 SHA-256 快得多,大文件更是差着好几倍。
     *
     * <p>⚠️ <b>老数据这一列可能是空的</b>:早期上传的文件没记 MD5,那就享受不到秒传
     * (内容判重仍由 {@code fileHash} 那条老路负责)。
     */
    private String fileMd5;

    /** 处理状态:0待处理 1向量化中 2已完成 3失败(见 {@code AiCustomerServiceMdStatusEnum}) */
    private Integer status;

    /** 备注(运营可以给文件加个说明) */
    private String remark;

    /** 所属知识库 ID —— null 表示默认知识库 */
    private Long kbId;

    /** 切分后的 chunk 总数(向量化完成后回写) */
    private Integer chunkCount;

    /** 已入库的向量条数(向量化完成后回写) */
    private Integer vectorCount;

    /** 处理失败时的错误原因 */
    private String errorMsg;

    /** 实际使用的向量模型编码(向量化时回写) */
    private String embeddingModel;

    /** 上传人(本项目还没接鉴权,一律留 null) */
    private Long userId;

    /** 软删标记:true = 已删除,查询时要带上 {@code deleted = false} */
    private Boolean deleted;

    /** 软删时间 */
    private Instant deletedTime;

    /** 创建时间(数据库默认值 CURRENT_TIMESTAMP —— <b>插入时别自己填</b>) */
    private Instant createTime;

    /** 更新时间(数据库默认值 CURRENT_TIMESTAMP + 触发器自动维护) */
    private Instant updateTime;
}
