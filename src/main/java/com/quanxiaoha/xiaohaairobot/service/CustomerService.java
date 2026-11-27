package com.quanxiaoha.xiaohaairobot.service;

import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdDeleteReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileListReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdFileVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdRemarkReqVO;
import com.quanxiaoha.xiaohaairobot.model.vo.customer.MdUploadRspVO;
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
     * 上传 Markdown 问答文件。
     *
     * <p>只做「存文件 + 记一条待处理记录」,不切分、不向量化 ——
     * 那两件事耗时是秒级到分钟级,放在同步请求里 HTTP 早超时了。
     *
     * @param file 上传的 {@code .md} 文件
     * @return 刚落库那条记录的信息(id / 文件名 / 大小 / hash / 状态)
     */
    Response<MdUploadRspVO> uploadMarkdownFile(MultipartFile file);

    /**
     * 文件管理列表 —— 分页查。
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
}
