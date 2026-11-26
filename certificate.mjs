const hex = (value) => Buffer.from(String(value ?? '').replace(/[^\u0020-\u00ff]/g, '?'),'latin1').toString('hex');
function text(value, x, y, size, font = 'F1') {
  return 'BT /' + font + ' ' + size + ' Tf ' + x + ' ' + y + ' Td <' + hex(value) + '> Tj ET\n';
}
export function certificatePDF(record, issued) {
  const lines = [
    ['Name in parish register',record.name],['Record date',record.date],['Minister',record.minister],
    ['Register reference',[record.book,record.page,record.entry].filter(Boolean).join(' / ')],
    ['Certificate number',issued?.number || 'Preview'],['Issue date',issued?.issued?.slice(0,10) || 'Pending issuance']
  ];
  let draw = '0.64 0.48 0.21 RG 1.4 w 42 42 511 758 re S\n0.09 0.17 0.27 rg\n';
  draw += text('St. Joseph Cathedral Parish',75,755,25,'F2');
  draw += text('Alaminos City, Pangasinan',75,725,14);
  draw += text(record.type + ' Certificate',75,650,28,'F2');
  draw += '0.81 0.69 0.47 rg\n' + text('DEMONSTRATION SAMPLE',75,603,25,'F2') + '0.09 0.17 0.27 rg\n';
  for (const [i,[label,value]] of lines.entries()) {
    draw += text(label,75,544-i*54,11);
    draw += text(value || '—',75,523-i*54,String(value || '').length > 48 ? 12 : 17,'F2');
  }
  draw += text('Sample parish record format for classroom demonstration.',75,140,12);
  draw += text('Use a parish-approved template for official certificates.',75,116,12);
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> /Contents 6 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Times-Bold /Encoding /WinAnsiEncoding >>',
    '<< /Length ' + Buffer.byteLength(draw) + ' >>\nstream\n' + draw + 'endstream'
  ];
  let output = '%PDF-1.4\n';
  const offsets = [];
  for (const [i,object] of objects.entries()) {
    offsets.push(Buffer.byteLength(output));
    output += (i+1) + ' 0 obj\n' + object + '\nendobj\n';
  }
  const xref = Buffer.byteLength(output);
  output += 'xref\n0 7\n0000000000 65535 f \n';
  for (const offset of offsets) output += String(offset).padStart(10,'0') + ' 00000 n \n';
  output += 'trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n' + xref + '\n%%EOF\n';
  return Buffer.from(output);
}
