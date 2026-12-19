package com.ragsprout.agent.domain;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 联网搜索 / 网页抓取得到的网页来源，供前端“网页来源”卡片展示。
 * 不参与知识库文档的 [n] 引用编号。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class WebSource {
    private String title;
    private String url;
    private String siteName;
    private String date;
    private String snippet;
    private String siteIcon;
}
