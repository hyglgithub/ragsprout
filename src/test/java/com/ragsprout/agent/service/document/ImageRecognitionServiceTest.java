package com.ragsprout.agent.service.document;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ImageRecognitionServiceTest {

    private SiliconFlowClient client;
    private SiliconFlowProperties config;
    private ImageRecognitionService service;

    @BeforeEach
    void setUp() {
        client = mock(SiliconFlowClient.class);
        config = new SiliconFlowProperties();
        config.setVisionModel("Qwen/Qwen3-VL-8B-Instruct");
        config.setVisionMaxTokens(1024);
        config.setVisionEnabled(true);
        service = new ImageRecognitionService(client, config);
    }

    private static byte[] pngOf(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, width, height);
        g.setColor(Color.BLUE);
        g.drawString("INV-2026-0042", 10, 20);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test
    void describeSendsDataUrlAndFormatsTitleAndText() throws Exception {
        when(client.vision(anyString(), anyString(), anyString(), eq("Qwen/Qwen3-VL-8B-Instruct")))
                .thenReturn("标题：季度销售报表\n描述：一张包含柱状图的表格截图。\n文字：销售额\n12000");

        ImageRecognitionService.ImageDescription description =
                service.describe(pngOf(60, 30), "chart.png");

        assertEquals("季度销售报表", description.title());
        assertTrue(description.text().contains("图片文件：chart.png"), description.text());
        assertTrue(description.text().contains("一张包含柱状图的表格截图。"), description.text());
        assertTrue(description.text().contains("销售额"), description.text());
        assertTrue(description.text().contains("12000"), description.text());
        assertFalse(description.text().contains("标题："), description.text());
        ArgumentCaptor<String> dataUrl = ArgumentCaptor.forClass(String.class);
        verify(client).vision(anyString(), anyString(), dataUrl.capture(), anyString());
        assertTrue(dataUrl.getValue().startsWith("data:image/png;base64,"));
        byte[] decoded = Base64.getDecoder().decode(dataUrl.getValue().substring("data:image/png;base64,".length()));
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(decoded));
        assertNotNull(sent);
        assertEquals(60, sent.getWidth());
        assertEquals(30, sent.getHeight());
    }

    @Test
    void describeDownscalesLargeImagesBeforeSending() throws Exception {
        when(client.vision(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("标题：大图\n描述：测试\n文字：无");

        service.describe(pngOf(2400, 1200), "big.png");

        ArgumentCaptor<String> dataUrl = ArgumentCaptor.forClass(String.class);
        verify(client).vision(anyString(), anyString(), dataUrl.capture(), anyString());
        String value = dataUrl.getValue();
        assertTrue(value.startsWith("data:image/jpeg;base64,"), value.substring(0, Math.min(40, value.length())));
        byte[] decoded = Base64.getDecoder().decode(value.substring("data:image/jpeg;base64,".length()));
        BufferedImage sent = ImageIO.read(new ByteArrayInputStream(decoded));
        assertNotNull(sent);
        assertTrue(sent.getWidth() <= 1600 && sent.getHeight() <= 1600,
                "downscaled size: " + sent.getWidth() + "x" + sent.getHeight());
        assertEquals(1600, sent.getWidth());
        assertEquals(800, sent.getHeight());
    }

    @Test
    void describeRejectsWhenVisionDisabled() throws Exception {
        config.setVisionEnabled(false);

        assertThrows(RagException.class, () -> service.describe(pngOf(20, 20), "a.png"));
        verifyNoInteractions(client);
    }

    @Test
    void describeRejectsBlankModelResponse() throws Exception {
        when(client.vision(anyString(), anyString(), anyString(), anyString())).thenReturn("   ");

        assertThrows(RagException.class, () -> service.describe(pngOf(20, 20), "a.png"));
    }

    @Test
    void describeHandlesResponseWithoutTitleLine() throws Exception {
        when(client.vision(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("一张白底蓝字的票据，金额 1280 元。");

        ImageRecognitionService.ImageDescription description =
                service.describe(pngOf(20, 20), "invoice.png");

        assertNull(description.title());
        assertTrue(description.text().contains("金额 1280 元"), description.text());
    }
}
