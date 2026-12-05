import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:rentaxis_core/rentaxis_core.dart';
import 'package:renter/widgets/business_logo.dart';

void main() {
  Future<void> pump(WidgetTester tester, String? url, {double size = 64}) =>
      tester.pumpWidget(MaterialApp(
        theme: MiftahTheme.light,
        home: Scaffold(
          body: Center(child: BusinessLogo(url: url, size: size)),
        ),
      ));

  testWidgets('a wide logo is fitted whole, not cropped to the square',
      (tester) async {
    await pump(tester, 'https://example.com/wide-logo.png');
    final image = tester.widget<Image>(find.byType(Image));
    expect(image.fit, BoxFit.contain);
  });

  testWidgets('the logo is inset from the rounded corners', (tester) async {
    await pump(tester, 'https://example.com/wide-logo.png', size: 64);
    final box = tester.getSize(find.byType(BusinessLogo));
    final img = tester.getSize(find.byType(Image));
    expect(box, const Size(64, 64));
    expect(img.width, lessThan(64));
    expect(img.height, lessThan(64));
  });

  testWidgets('no logo shows the storefront icon', (tester) async {
    await pump(tester, null);
    expect(find.byIcon(Icons.storefront_rounded), findsOneWidget);
    expect(find.byType(Image), findsNothing);
  });
}
