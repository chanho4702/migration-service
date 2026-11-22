package com.platform.migrationservice.migration.confluence.archive.index;

import com.platform.migrationservice.migration.confluence.archive.ArchiveCodes;
import com.platform.migrationservice.migration.confluence.archive.ArchiveException;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * entities.xml(Hibernate generic 형식)을 StAX로 한 번 훑으며 `<object>`를 하나씩 {@link ArchiveObject}로 넘긴다.
 *
 * <pre>{@code
 * <hibernate-generic datetime="...">
 *   <object class="Page" package="com.atlassian.confluence.pages">
 *     <id name="id">65538</id>
 *     <property name="title"><![CDATA[Home]]></property>
 *     <property name="space" class="Space" package="com.atlassian.confluence.spaces"><id name="id">98305</id></property>
 *     <collection name="bodyContents" class="java.util.Collection">...</collection>
 *   </object>
 * }</pre>
 *
 * 힙: 객체 하나 분량만 든다(속성 값 하나는 {@code maxValueChars}로 자른다). 파일 크기와 무관하다.
 *
 * XXE: DTD를 지원하지 않게 하고, 그래도 `<!DOCTYPE>`이 보이면 즉시 거부한다. 외부 엔터티도 끈다.
 * 컨플루언스 내보내기는 DOCTYPE을 쓰지 않으므로 정상 파일은 걸리지 않는다.
 */
public final class EntitiesXmlScanner {

    /** 값 하나가 상한을 넘었을 때 알림을 받는다(객체 클래스, id, 속성 이름). */
    public interface OversizeListener {
        void oversize(String className, String id, String property);
    }

    private final int maxValueChars;
    private final OversizeListener oversize;

    public EntitiesXmlScanner(int maxValueChars, OversizeListener oversize) {
        this.maxValueChars = maxValueChars;
        this.oversize = oversize;
    }

    static XMLInputFactory secureFactory() {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        // 합치지 않는다 — 거대한 CDATA를 한 문자열로 만들기 전에 상한에서 끊으려고
        factory.setProperty(XMLInputFactory.IS_COALESCING, false);
        return factory;
    }

    /**
     * @param sink 객체 하나마다 불린다. 예외를 던지면 스캔이 멈춘다
     * @return 넘긴 객체 수
     */
    public long scan(InputStream in, Consumer<ArchiveObject> sink) {
        XMLStreamReader reader = null;
        long count = 0;
        try {
            reader = secureFactory().createXMLStreamReader(in);
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.DTD) {
                    throw new ArchiveException(ArchiveCodes.XML_DOCTYPE_REJECTED, "entities.xml");
                }
                if (event == XMLStreamConstants.ENTITY_REFERENCE) {
                    throw new ArchiveException(ArchiveCodes.XML_DOCTYPE_REJECTED, "entity reference");
                }
                if (event == XMLStreamConstants.START_ELEMENT && "object".equals(reader.getLocalName())) {
                    sink.accept(readObject(reader));
                    count++;
                }
            }
            return count;
        } catch (XMLStreamException e) {
            String message = e.getMessage() == null ? "" : e.getMessage();
            if (message.contains("DOCTYPE") || message.contains("DTD") || message.contains("entity")) {
                throw new ArchiveException(ArchiveCodes.XML_DOCTYPE_REJECTED, location(e));
            }
            throw new ArchiveException(ArchiveCodes.XML_MALFORMED, location(e));
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (XMLStreamException ignored) {
                    // 닫기 실패는 원래 예외를 가리지 않게 삼킨다
                }
            }
        }
    }

    private static String location(XMLStreamException e) {
        return e.getLocation() == null ? "entities.xml"
                : "entities.xml line " + e.getLocation().getLineNumber();
    }

    /** reader는 `<object>` START에 있다. 끝나면 `</object>` END에 있다. */
    private ArchiveObject readObject(XMLStreamReader reader) throws XMLStreamException {
        String className = attr(reader, "class");
        String id = null;
        Map<String, ArchiveObject.Value> props = new LinkedHashMap<>();
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.END_ELEMENT) {
                break; // </object>
            }
            if (event != XMLStreamConstants.START_ELEMENT) {
                rejectDangerous(event);
                continue;
            }
            String tag = reader.getLocalName();
            switch (tag) {
                case "id" -> id = readText(reader, className, id, "id");
                case "property" -> {
                    String name = attr(reader, "name");
                    ArchiveObject.Value value = readProperty(reader, className, id, name);
                    if (name != null && value != null) {
                        props.put(name, value);
                    }
                }
                default -> skip(reader); // collection 등
            }
        }
        return new ArchiveObject(className, id, props);
    }

    /** `<property>` 하나. 자식 `<id>`가 있으면 참조, 없으면 텍스트. */
    private ArchiveObject.Value readProperty(XMLStreamReader reader, String className, String id, String name)
            throws XMLStreamException {
        String refClass = attr(reader, "class");
        StringBuilder text = new StringBuilder();
        boolean truncated = false;
        String refId = null;
        while (reader.hasNext()) {
            int event = reader.next();
            switch (event) {
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> {
                    if (!truncated) {
                        int len = reader.getTextLength();
                        if (text.length() + len > maxValueChars) {
                            truncated = true;
                            text.setLength(0);
                            text.trimToSize();
                        } else {
                            text.append(reader.getTextCharacters(), reader.getTextStart(), len);
                        }
                    }
                }
                case XMLStreamConstants.START_ELEMENT -> {
                    if ("id".equals(reader.getLocalName())) {
                        refId = readText(reader, className, id, name);
                    } else {
                        skip(reader); // 복합 값 — 담지 않는다
                    }
                }
                case XMLStreamConstants.END_ELEMENT -> {
                    if (refId != null) {
                        return ArchiveObject.Value.ref(refClass, refId.trim());
                    }
                    if (truncated) {
                        oversize.oversize(className, id, name);
                        return null;
                    }
                    return ArchiveObject.Value.text(text.toString());
                }
                default -> rejectDangerous(event);
            }
        }
        throw new XMLStreamException("unexpected end in property");
    }

    private String readText(XMLStreamReader reader, String className, String id, String name)
            throws XMLStreamException {
        StringBuilder text = new StringBuilder();
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA
                    || event == XMLStreamConstants.SPACE) {
                if (text.length() + reader.getTextLength() > 4096) {
                    throw new ArchiveException(ArchiveCodes.XML_VALUE_TOO_LARGE, className + ":" + name);
                }
                text.append(reader.getTextCharacters(), reader.getTextStart(), reader.getTextLength());
            } else if (event == XMLStreamConstants.START_ELEMENT) {
                skip(reader);
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                return text.toString().trim();
            } else {
                rejectDangerous(event);
            }
        }
        throw new XMLStreamException("unexpected end in id");
    }

    private static void skip(XMLStreamReader reader) throws XMLStreamException {
        int depth = 1;
        while (depth > 0 && reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                depth--;
            } else {
                rejectDangerous(event);
            }
        }
    }

    private static void rejectDangerous(int event) {
        if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE) {
            throw new ArchiveException(ArchiveCodes.XML_DOCTYPE_REJECTED, "entities.xml");
        }
    }

    private static String attr(XMLStreamReader reader, String name) {
        return reader.getAttributeValue(null, name);
    }
}
