/**
 * N3 最小 PDF 写出器：每页一张 JPEG（DCTDecode），A4 满幅贴图。
 *
 * 为什么自己写 PDF 而不是用 PDFKit：HarmonyOS 的 pdfservice 是 HMS 能力，
 * 建文档要挂华为服务与账号，离线不可用；PDF 文件格式本身对“整页贴一张图”
 * 这种用法只需要几十行：文件头 + 若干间接对象 + xref + trailer。
 * 医学报告交出去只要求能打印、能发微信，图片页在 150dpi 下打印完全够。
 *
 * 页面单位固定 595×842 pt（A4），图按 MediaBox 铺满。
 */

const PAGE_W: number = 595;
const PAGE_H: number = 842;

function ascii(s: string): Uint8Array {
  const out: Uint8Array = new Uint8Array(s.length);
  for (let i = 0; i < s.length; i++) {
    out[i] = s.charCodeAt(i) & 0xFF;
  }
  return out;
}

function join(parts: Uint8Array[]): Uint8Array {
  let n: number = 0;
  for (let i = 0; i < parts.length; i++) {
    n += parts[i].length;
  }
  const out: Uint8Array = new Uint8Array(n);
  let at: number = 0;
  for (let i = 0; i < parts.length; i++) {
    out.set(parts[i], at);
    at += parts[i].length;
  }
  return out;
}

export class PdfDoc {
  private body: Uint8Array[] = [];
  private bodyLen: number = 0;
  private offsets: number[] = [];
  private pageObj: number[] = [];
  /** 1=Catalog、2=Pages 是固定占用的对象号，从 3 开始分配。 */
  private objectCount: number = 2;

  private emit(bytes: Uint8Array): void {
    this.body.push(bytes);
    this.bodyLen += bytes.length;
  }

  /** 开始一个新对象，返回对象号；先写 "<n> 0 obj" 头。 */
  private begin(): number {
    this.objectCount++;
    this.offsets[this.objectCount] = this.bodyLen;
    this.emit(ascii(`${this.objectCount} 0 obj\n`));
    return this.objectCount;
  }

  private end(): void {
    this.emit(ascii('endobj\n'));
  }

  /** 加一页：jpeg 为完整 JPEG 字节。 */
  addPage(jpeg: Uint8Array, pxW: number, pxH: number): void {
    // Page 对象先占位：Kids 里要引用它，内容对象号可以后填
    const pageNo: number = this.nextFree();
    this.pageObj.push(pageNo);
    // 图片对象
    const imgNo: number = this.begin();
    this.emit(ascii(`<< /Type /XObject /Subtype /Image /Width ${pxW} /Height ${pxH} ` +
      `/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.length} >>\nstream\n`));
    this.emit(jpeg);
    this.emit(ascii('\nendstream\n'));
    this.end();
    // 内容流：把图铺满整页
    const contentNo: number = this.begin();
    const ops: string = `q\n${PAGE_W} 0 0 ${PAGE_H} 0 0 cm\n/Im0 Do\nQ\n`;
    this.emit(ascii(`<< /Length ${ops.length} >>\nstream\n${ops}endstream\n`));
    this.end();
    // 现在补 Page 对象（对象号必须顺序写出，所以 Page 放在最后写，对象号提前定）
    this.offsets[pageNo] = this.bodyLen;
    this.emit(ascii(`${pageNo} 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${PAGE_W} ${PAGE_H}] ` +
      `/Resources << /XObject << /Im0 ${imgNo} 0 R >> >> /Contents ${contentNo} 0 R >>\nendobj\n`));
  }

  /** 预留一个对象号（只记账，不写字节）。 */
  private nextFree(): number {
    this.objectCount++;
    return this.objectCount;
  }

  /** 组装完整文件。 */
  build(): Uint8Array {
    const kids: string[] = [];
    for (let i = 0; i < this.pageObj.length; i++) {
      kids.push(`${this.pageObj[i]} 0 R`);
    }
    const out: Uint8Array[] = [];
    out.push(ascii('%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n'));
    // 对象 1 Catalog、对象 2 Pages 必须排在最前，偏移量按实际累计
    const head1: Uint8Array = ascii('1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n');
    const head2: Uint8Array = ascii(`2 0 obj\n<< /Type /Pages /Kids [${kids.join(' ')}] ` +
      `/Count ${this.pageObj.length} >>\nendobj\n`);
    out.push(head1);
    out.push(head2);
    // body 从「文件头 + 对象1 + 对象2」之后开始；少算任何一段，xref 全表偏移错位，PDF 直接打不开
    const shift: number = out[0].length + head1.length + head2.length;
    for (let i = 0; i < this.body.length; i++) {
      out.push(this.body[i]);
    }
    const total: number = shift + this.bodyLen;
    // xref
    const xref: string[] = [];
    xref.push(`xref\n0 ${this.objectCount + 1}\n`);
    xref.push('0000000000 65535 f \n');
    // 对象 1、2 的偏移必须从“文件第 0 字节”算，不能从 body 起点算：
    // 文件头（%PDF-1.4 + 二进制注释）也是文件的一部分，漏掉它整张 xref 就错位，
    // 宽容的渲染器照样显示，严格解析器（Adobe / pdfium / pymupdf）直接判 0 页。
    const headerLen: number = out[0].length;
    const off1: number = headerLen;
    const off2: number = headerLen + head1.length;
    const idx: number[] = [];
    for (let n = 1; n <= this.objectCount; n++) {
      let off: number = -1;
      if (n === 1) {
        off = off1;
      } else if (n === 2) {
        off = off2;
      } else if (this.offsets[n] !== undefined) {
        off = this.offsets[n] + shift;
      }
      idx.push(off);
    }
    for (let n = 1; n <= this.objectCount; n++) {
      const off: number = idx[n - 1];
      xref.push(`${PdfDoc.pad10(off < 0 ? 0 : off)} 00000 n \n`);
    }
    const tail: string = `${xref.join('')}trailer\n<< /Size ${this.objectCount + 1} /Root 1 0 R >>\n` +
      `startxref\n${total}\n%%EOF\n`;
    out.push(ascii(tail));
    return join(out);
  }

  private static pad10(n: number): string {
    let s: string = `${Math.max(0, Math.floor(n))}`;
    while (s.length < 10) {
      s = `0${s}`;
    }
    return s;
  }

  static pageWidth(): number {
    return PAGE_W;
  }

  static pageHeight(): number {
    return PAGE_H;
  }
}
