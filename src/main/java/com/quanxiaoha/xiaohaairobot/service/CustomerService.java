package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.CheckFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.ChunkUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdReVectorizeReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MergeFileRspVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.UploadDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.utils.PageResponse;
import com.quanxiaoha.xiaohaairobot.utils.Response;
import org.springframework.web.multipart.MultipartFile;

/**
 * AI 智能客服业务接口。
 *
 * <p>知识库问答文件的上传 / 管理都在这儿。向量化那部分是异步的,不在这个接口的同步路径上。
 */
public interface CustomerService {

    /**
     * 上传知识库问答文件。
     *
     * <p><b>支持的格式</b>:Markdown({@code .md} / {@code .markdown})、
     * PDF({@code .pdf})、Word({@code .doc} / {@code .docx})、TXT({@code .txt})
     * —— 白名单统一在 {@link com.quanxiaoha.xiaohaairobot.support.KnowledgeFileType}。
     *
     * <p>只做「存文件 + 记一条待处理记录」,不切分、不向量化 ——
     * 那两件事耗时是秒级到分钟级,放在同步请求里 HTTP 早超时了。
     *
     * @param file  上传的问答文件
     * @param kbId  所属知识库 ID;null = 默认知识库
     *              (文件归属哪个库,决定它能被哪个库的问题检索到)
     * @return 刚落库那条记录的信息(id / 文件名 / 大小 / hash / 状态)
     */
    Response<MdUploadRspVO> uploadFile(MultipartFile file, Long kbId);

    /**
     * 上传知识库问答文件(不指定知识库)—— 落到默认知识库。
     *
     * <p>⚠️ 这是给「不关心知识库」的调用方留的:文件落到默认知识库名下,
     * 而不是「不属于任何知识库」—— 后者按库过滤时会被一起挡掉,
     * 表现是「刚传上去的知识,选了知识库就问不到了」。
     *
     * @param file 上传的问答文件
     * @return 刚落库那条记录的信息
     */
    default Response<MdUploadRspVO> uploadFile(MultipartFile file) {
        return uploadFile(file, null);
    }

    /**
     * 文件检查 —— <b>秒传 / 断点续传</b>的前置查询。
     *
     * <p>前端把大文件切成片之前,先拿文件 MD5 来问一句「这个文件是不是已经传过了」:
     * <ul>
     *   <li>内容已经在知识库里 → <b>秒传</b>:一个字节都不用再传;</li>
     *   <li>有个上传会话传到一半 → <b>断点续传</b>:只补传缺的那几片;</li>
     *   <li>什么都没有 → 从头传。</li>
     * </ul>
     *
     * <p>⚠️ 这是个<b>只读</b>接口:不建会话、不写库(建会话是「分片上传」接口的事)。
     *
     * @param req 文件 MD5(+ 知识库)
     * @return 要不要传、已经传了哪几片
     */
    Response<CheckFileRspVO> checkFile(CheckFileReqVO req);

    /**
     * 分片上传 —— 传一片文件。
     *
     * <p>第一次传某片时会<b>顺手建一条上传会话</b>(同一份内容 + 同一个知识库,只会有一条);
     * 之后每一片都挂在这条会话上。断点续传时,前端只要补传
     * {@code checkFile} 告诉它缺的那几片。
     *
     * <p>⚠️ <b>分片可以并行传</b>:后端不指望它们按顺序到达 ——
     * 合并时会按分片序号排好序再拼。
     *
     * @param req  分片的元信息(文件 MD5 / 分片序号 / 总片数 / 文件名……)
     * @param file 这一片的二进制内容
     * @return 会话 ID + 当前进度
     */
    Response<ChunkUploadRspVO> uploadChunk(ChunkUploadReqVO req, MultipartFile file);

    /**
     * 分片合并 —— 把传齐的分片拼成一个完整的文件,登记进知识库。
     *
     * <p>⚠️ <b>幂等</b>:同一个文件合并两次,第二次直接返回第一次的结果 ——
     * 前端重试、用户手滑点两下,都不该拼出两个文件、向量化两遍
     * (embedding 接口照收钱,向量表里还会多出一份重复的向量)。
     *
     * <p>⚠️ <b>合并后会校验 MD5 和文件大小</b>:和前端一开始给的值对不上,
     * 说明分片传漏了或传错了 —— 直接报错,别把一份残缺的文件塞进知识库。
     *
     * @param req 文件 MD5(+ 知识库)
     * @return 合并后的知识库文件信息
     */
    Response<MergeFileRspVO> mergeFile(MergeFileReqVO req);

    /**
     * 文件管理列表 —— 分页查。
     *
     * <p>⚠️ <b>列表里有两种行</b>:知识库文件,和<b>还没合并完的上传会话</b>
     * (大文件传到一半断了,分片还躺在磁盘上)。靠 {@code recordType} 区分。
     *
     * @param req 查询条件(知识库 / 状态 / 页码)
     * @return 一页文件(数组)+ 翻页信息(总数 / 总页数,在信封层)
     */
    PageResponse<MdFileVO> listFiles(MdFileListReqVO req);

    /**
     * 改备注 —— 只改 {@code remark} 一列,别的列一律不碰。
     *
     * @param req 文件 ID + 新备注
     * @return true = 改到了;false = 文件不存在
     */
    Response<Boolean> updateRemark(MdRemarkReqVO req);

    /**
     * 重新切分 + 重新向量化 —— 按<b>当前的</b>切分参数把这个文件重来一遍。
     *
     * <p>⚠️ <b>为什么需要它</b>:切分参数({@code app.customer-service.vectorize.*})
     * 是启动时加载的,改了配置只影响<b>之后</b>上传的文件 ——
     * 已经入库的那些,向量还是按老参数切出来的,不会自己变。
     * 「删了重传」当然也行,但那是把整条上传流程(上传 → 落盘 → 判重 → 排队)重走一遍,
     * 而这里只需要重新调一次 embedding。
     *
     * <p>⚠️ <b>「待处理」「向量化中」的文件不许重建</b>:异步线程正拿着它干活,
     * 再打回「待处理」就是让它被处理两遍(embedding 白花钱,向量表里多一份重复的向量)。
     *
     * @param req 文件 ID
     * @return true = 已经重新排队了(向量化是异步的,稍后状态会变成「已完成」)
     */
    Response<Boolean> reVectorize(MdReVectorizeReqVO req);

    /**
     * 删除问答文件 —— <b>物理删除</b>:文件行、磁盘上的文件、这个文件下的向量,全清掉。
     *
     * <p>⚠️ <b>「待处理」「向量化中」的文件不许删</b>(抛
     * {@code ResponseCodeEnum.MD_FILE_CANT_DELETE}):异步线程可能正拿着它干活,
     * 删了只会让那次向量化白跑。只有「已完成」「失败」的文件能删。
     *
     * <p>⚠️ 磁盘上的文件是应用侧删的(数据库管不了文件系统);
     * 向量表是框架(PGvector)建的、挂不上外键,也得应用侧自己清。
     *
     * @param req 文件 ID
     * @return true = 删掉了
     */
    Response<Boolean> deleteFile(MdDeleteReqVO req);

    /**
     * 删除一个<b>还没合并完的上传会话</b> —— 连同它的分片文件和分片记录一起清掉。
     *
     * <p>⚠️ <b>这是给「传到一半被中断」的大文件准备的</b>:用户传了一半就走了,
     * 会话一直占着唯一索引 {@code uk_file_storage_active_md5} 的坑位
     * (同一份文件在它过期前传不上去),分片文件还躺在磁盘上。删掉它,坑位让出来,
     * 碎片也一并清干净 —— 用户下一次传同一份文件就能从头传。
     *
     * <p>⚠️ <b>已经合并进知识库的会话不走这条路</b>:那种会话的内容已经是知识库文件了,
     * 要删得走 {@link #deleteFile}(删知识库文件),否则知识库里会留下一个没有源文件的记录。
     *
     * @param req 上传会话 ID
     * @return true = 删掉了
     */
    Response<Boolean> deleteUpload(UploadDeleteReqVO req);
}
