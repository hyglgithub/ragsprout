import type { Node as MdAstNode, Nodes, Parent, RootContent, Root, Text } from 'mdast'
import { findAndReplace } from 'mdast-util-find-and-replace'
import { fromMarkdown } from 'mdast-util-from-markdown'
import { gfmFromMarkdown } from 'mdast-util-gfm'
import { mathFromMarkdown } from 'mdast-util-math'
import { gfm } from 'micromark-extension-gfm'
import { math } from 'micromark-extension-llm-math'
import type { Source } from '../chat/view.js'

/** 正文里的 [citation:N]，已换成对应来源 */
export interface CitationNode extends MdAstNode {
  type: 'citation'
  source: Source
  /** 紧跟角标的中文标点，和角标一起渲染在 nowrap 容器里，避免标点被挤到下一行 */
  trailing?: string
}

declare module 'mdast' {
  interface RootContentMap {
    citation: CitationNode
  }

  interface PhrasingContentMap {
    citation: CitationNode
  }
}

const text = (value: string): Text => ({ type: 'text', value })

type MathExtension = ReturnType<typeof math>
type MathConstruct = Exclude<
  NonNullable<NonNullable<MathExtension['text']>[string]>,
  readonly unknown[]
>

/**
 * micromark-extension-llm-math 的 dev 构建中，行内公式 `\(...\)` 在前一个字符也是反斜杠时
 * （例如正文里出现连续的 `\\\`）不会按 previous() 语义跳过，而是触发 devlop 断言
 * "expected correct previous"，导致开发模式下整页崩溃。这里在进入 tokenizer 前按同样语义跳过，
 * 行为与生产构建及扩展本意保持一致，`$...$` / `$$...$$` 公式不受影响。
 */
const createMathExtension = (): MathExtension => {
  const extension = math({ singleDollarTextMath: true })
  const texText = extension.text?.[92]
  const tokenize = texText && !Array.isArray(texText) ? texText.tokenize : undefined
  if (!texText || Array.isArray(texText) || !tokenize) {
    return extension
  }
  const guarded: MathConstruct = {
    ...texText,
    tokenize(effects, ok, nok) {
      if (this.previous === 92) {
        return nok
      }
      return tokenize.call(this, effects, ok, nok)
    },
  }
  return { ...extension, text: { ...extension.text, 92: guarded } }
}

/**
 * 解析正文，并把渲染器不单独处理的节点提前换掉，渲染时无需再读原文：
 * - 传入 sources 时，[citation:N] 换成角标节点，找不到来源的直接去掉
 * - disableLink 时链接只保留文字
 * - 删除线保留原样的 ~ 定界符，脚注、引用式链接与定义显示原文
 */
export function toMdAst(
  input: string,
  { sources, disableLink }: { sources: Source[] | undefined; disableLink: boolean }
): Root {
  const ast = fromMarkdown(input, {
    extensions: [
      // codeIndented 语法导致有前导空格的列表无法正常渲染
      { ...gfm(), disable: { null: ['codeIndented'] } },
      createMathExtension(),
    ],
    mdastExtensions: [gfmFromMarkdown(), mathFromMarkdown()],
  })
  if (sources) {
    const sourcesByIndex = new Map(sources.map((source) => [source.index, source]))
    findAndReplace(
      ast,
      [
        /\[citation:(\d+)\]([。，、；：！？]?)/g,
        (_: string, index: string, punctuation?: string): CitationNode | string => {
          const source = sourcesByIndex.get(Number(index))
          if (!source) {
            return punctuation ?? ''
          }
          return { type: 'citation', source, trailing: punctuation ?? '' }
        },
      ],
      { ignore: ['linkReference'] }
    )
  }
  const raw = (node: Nodes) => input.slice(node.position?.start.offset, node.position?.end.offset)
  // 先处理子节点，再按需把当前节点换成若干节点
  const simplify = (node: Nodes): Nodes[] => {
    if ('children' in node) {
      ;(node as Parent).children = node.children.flatMap(simplify) as RootContent[]
    }
    switch (node.type) {
      case 'link':
        return disableLink ? node.children : [node]
      case 'delete': {
        // 解析器保证首尾定界符等长
        const delimiter = raw(node).match(/^~+/)?.[0] ?? ''
        return [text(delimiter), ...node.children, text(delimiter)]
      }
      case 'footnoteReference':
      case 'imageReference':
      case 'linkReference':
        return [text(raw(node))]
      case 'footnoteDefinition':
      case 'definition':
        return [{ type: 'paragraph', children: [text(raw(node))] }]
      default:
        return [node]
    }
  }
  simplify(ast)
  return ast
}
