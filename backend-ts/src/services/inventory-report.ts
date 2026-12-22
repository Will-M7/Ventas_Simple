import PDFDocument from 'pdfkit';
import { zipSync, strToU8 } from 'fflate';
export interface Item {
  barcode: string | null;
  name: string;
  category_name: string | null;
  brand_name: string | null;
  stock: number;
  min_stock: number;
  state: 0 | 1 | 2;
  sale_price_cents: number;
  is_available_web: boolean;
  average_cost_cents?: number;
}
export interface Report {
  name: string;
  date: string;
  items: Item[];
  costs: boolean;
}
const states = ['EN STOCK', 'STOCK BAJO', 'SIN STOCK'] as const;
function table(report: Report) {
  const headers = [
    'Código de barras',
    'Producto',
    'Categoría',
    'Marca',
    'Stock actual',
    'Stock mínimo',
    'Estado',
    'Precio venta',
    'Web',
  ];
  if (report.costs) headers.push('Costo unitario', 'Valorización');
  const totals = [0, 0, 0];
  const lines = report.items.map((p) => {
    totals[p.state] = totals[p.state]! + 1;
    const values = [
      p.barcode ?? '',
      p.name,
      p.category_name ?? '',
      p.brand_name ?? '',
      p.stock,
      p.min_stock,
      states[p.state],
      p.sale_price_cents / 100,
      p.is_available_web ? 'Sí' : 'No',
    ];
    if (report.costs)
      values.push(p.average_cost_cents! / 100, Number(BigInt(p.average_cost_cents!) * BigInt(p.stock)) / 100);
    return values;
  });
  const summary = ['Total productos  ' + lines.length, ...states.map((state, i) => state + '  ' + totals[i])];
  return { headers, lines, summary };
}

export async function inventoryPdf(report: Report) {
  const { headers, lines, summary } = table(report);
  const doc = new PDFDocument({ size: 'A4', layout: 'landscape', margin: 0, autoFirstPage: false });
  const bytes: Buffer[] = [];
  const finished = new Promise<Buffer>((resolve, reject) => {
    doc.on('data', (chunk) => bytes.push(chunk));
    doc.on('error', reject);
    doc.on('end', () => resolve(Buffer.concat(bytes)));
  });
  const widths = [
    87,
    report.costs ? 122 : 208,
    78,
    68,
    52,
    54,
    68,
    65,
    32,
    ...(report.costs ? [72, 88] : []),
  ];
  const navy = '#173653',
    teal = '#086B69',
    ink = '#21384A';
  function label(
    value: string,
    x: number,
    y: number,
    w: number,
    size: number,
    color = ink,
    bold = false,
    right = false,
  ) {
    doc
      .font(bold ? 'Helvetica-Bold' : 'Helvetica')
      .fontSize(size)
      .fillColor(color);
    const text = value.replace(/\s+/g, ' ');
    while (size > 6 && doc.widthOfString(text) > w - 8) doc.fontSize(--size);
    doc.text(text, x + 4, y, {
      width: w - 8,
      height: size + 3,
      ellipsis: true,
      align: right ? 'right' : 'left',
    });
  }
  const perPage = 22,
    pages = Math.max(1, Math.ceil(lines.length / perPage));
  const width = widths.reduce((a, b) => a + b);
  for (let page = 0; page < pages; page++) {
    doc.addPage();
    label('Inventario   /   ' + report.name, 26, 22, 585, 17, navy, true);
    label(report.date, 610, 26, 196, 10, teal, true, true);
    summary.forEach((v, i) => {
      doc
        .roundedRect(26 + (i * width) / 4, 53, width / 4 - 5, 28, 4)
        .fill(['#E9F0F8', '#DCF5EF', '#FFF0C2', '#FCE1DF'][i]!);
      label(v, 33 + (i * width) / 4, 62, width / 4 - 14, 9, navy, true);
    });
    doc.rect(26, 92, width, 23).fill(navy);
    let x = 26;
    headers.forEach((v, i) => {
      label(v, x, 100, widths[i]!, 8, 'white', true);
      x += widths[i]!;
    });
    lines.slice(page * perPage, (page + 1) * perPage).forEach((line, j) => {
      const y = 115 + j * 20;
      if (j % 2) doc.rect(26, y, width, 20).fill('#F1F5F8');
      x = 26;
      line.forEach((v, i) => {
        const w = widths[i]!,
          money = typeof v === 'number' && i >= 7;
        if (i === 6)
          doc
            .roundedRect(x, y + 2, w - 2, 16, 3)
            .fill(['#DCF5EF', '#FFF0C2', '#FCE1DF'][report.items[page * perPage + j]!.state]!);
        label(money ? 'S/ ' + v.toFixed(2) : String(v), x, y + 6, w, 8, ink, i === 6, typeof v === 'number');
        x += w;
      });
    });
    label('Página ' + (page + 1) + ' de ' + pages, 26, 569, width, 9, navy, true, true);
  }
  doc.end();
  return finished;
}

const xml = (value: string) =>
  value
    .replace(/[\x00-\x08\x0B\x0C\x0E-\x1F]/g, '')
    .replaceAll('&', '&amp;')
    .replaceAll('<', '&lt;')
    .replaceAll('>', '&gt;');
const letter = (i: number) => String.fromCharCode(65 + i);
const ns = 'http://schemas.openxmlformats.org';
const main = ns + '/spreadsheetml/2006/main';
const rel = ns + '/officeDocument/2006/relationships';
const relationships = (links: string[][]) =>
  '<Relationships xmlns="' +
  ns +
  '/package/2006/relationships">' +
  links
    .map(([type, target], i) => `<Relationship Id="rId${i + 1}" Type="${rel}/${type}" Target="${target}"/>`)
    .join('') +
  '</Relationships>';
// Inline strings preserve leading zeroes and never interpret user input as formulas.
export function inventoryXlsx(report: Report) {
  const { headers, lines, summary } = table(report),
    last = letter(headers.length - 1);
  const content = [
    ['Inventario   /   ' + report.name + '     ' + report.date],
    [summary.join('       •       ')],
    headers,
    ...lines,
  ];
  const sheetRows = content
    .map(
      (row, j) =>
        `<row r="${j + 1}" ht="${j === 0 ? 28 : 21}" customHeight="1">` +
        row
          .map((v, i) => {
            const style =
              j === 0 || j === 2
                ? 1
                : j === 1
                  ? 2
                  : i === 6
                    ? 2 + report.items[j - 3]!.state
                    : i >= 7 && typeof v === 'number'
                      ? 5
                      : 0;
            return (
              `<c r="${letter(i)}${j + 1}" s="${style}" ` +
              (typeof v === 'number'
                ? `t="n"><v>${v}</v>`
                : `t="inlineStr"><is><t xml:space="preserve">${xml(v)}</t></is>`) +
              '</c>'
            );
          })
          .join('') +
        '</row>',
    )
    .join('');
  const widths = [23, 39, 23, 21, 16, 17, 18, 18, 10, 19, 21];
  const cols = headers
    .map((_, i) => `<col min="${i + 1}" max="${i + 1}" width="${widths[i]}" customWidth="1"/>`)
    .join('');
  const styles = `<styleSheet xmlns="${main}">
 <numFmts count="1"><numFmt numFmtId="164" formatCode="&quot;S/ &quot;#,##0.00"/></numFmts>
 <fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><color rgb="FFFFFFFF"/><sz val="11"/><name val="Calibri"/></font></fonts>
 <fills count="6"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill>
 ${['173653', 'DCF5EF', 'FFE3A1', 'FCE1DF'].map((color) => `<fill><patternFill patternType="solid"><fgColor rgb="FF${color}"/></patternFill></fill>`).join('')}</fills>
 <borders count="1"><border/></borders><cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
 <cellXfs count="6">${[0, 2, 3, 4, 5, 0].map((fill, i) => `<xf numFmtId="${i === 5 ? 164 : 0}" fontId="${i === 1 ? 1 : 0}" fillId="${fill}" borderId="0" xfId="0" applyNumberFormat="1" applyFill="1" applyFont="1"/>`).join('')}</cellXfs>
 <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles></styleSheet>`;
  const mime = 'application/vnd.openxmlformats-officedocument.spreadsheetml.';
  const files: Record<string, string> = {
    '[Content_Types].xml': `<Types xmlns="${ns}/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="${mime}sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="${mime}styles+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="${mime}worksheet+xml"/></Types>`,
    '_rels/.rels': relationships([['officeDocument', 'xl/workbook.xml']]),
    'xl/workbook.xml': `<workbook xmlns="${main}" xmlns:r="${rel}"><sheets><sheet name="Inventario" sheetId="1" r:id="rId1"/></sheets></workbook>`,
    'xl/_rels/workbook.xml.rels': relationships([
      ['worksheet', 'worksheets/sheet1.xml'],
      ['styles', 'styles.xml'],
    ]),
    'xl/styles.xml': styles,
    'xl/worksheets/sheet1.xml': `<worksheet xmlns="${main}"><sheetViews><sheetView workbookViewId="0"><pane ySplit="3" topLeftCell="A4" activePane="bottomLeft" state="frozen"/></sheetView></sheetViews><cols>${cols}</cols><sheetData>${sheetRows}</sheetData><autoFilter ref="A3:${last}${content.length}"/><mergeCells count="2"><mergeCell ref="A1:${last}1"/><mergeCell ref="A2:${last}2"/></mergeCells></worksheet>`,
  };
  return Buffer.from(zipSync(Object.fromEntries(Object.entries(files).map(([key, v]) => [key, strToU8(v)]))));
}
