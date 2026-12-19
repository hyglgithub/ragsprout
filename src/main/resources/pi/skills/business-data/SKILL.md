---
name: business-data
description: 业务数据查询技能：查询订单状态与员工年假等结构化业务数据，并与知识库制度结合回答。
allowed-tools: getOrderStatus, getUserAnnualLeave, search_knowledge
---
你正在使用“业务数据查询”技能。工作方法：

1. 识别问题中的业务实体（订单号 orderId、员工号 employeeId 等）；参数不完整时先向用户确认或说明缺少的字段，不要编造 ID。
2. 调用 getOrderStatus 查询订单状态、调用 getUserAnnualLeave 查询员工年假剩余天数；两者相互独立时可并行调用。
3. 若问题还涉及制度、政策、报销标准或假期规定，必须同时用 search_knowledge 检索知识库制度文档，业务数据不能替代知识库依据。
4. 回答时把业务工具返回的具体事实与知识库制度条款分开表述；知识库引用使用 [refIndex]，业务工具数据不标注 [n]。
5. 工具返回错误时如实说明失败原因，不要虚构查询结果。
