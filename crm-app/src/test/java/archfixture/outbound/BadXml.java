package archfixture.outbound;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMResult;
import javax.xml.transform.stream.StreamSource;
import javax.xml.parsers.SAXParserFactory;

/** 反例 #162 复审 🟡A P2：XML 按系统标识符（网址）取文档——DocumentBuilder.parse("http://…")、Transformer 读网址、SAX XMLReader.parse(网址) */
public class BadXml {
  Object parse() throws Exception {
    return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse("http://example.test/a.xml");
  }

  void transform() throws Exception {
    TransformerFactory.newInstance().newTransformer().transform(new StreamSource("http://example.test/a.xml"), new DOMResult());
  }

  void sax() throws Exception {
    SAXParserFactory.newInstance().newSAXParser().getXMLReader().parse("http://example.test/a.xml");
  }
}
