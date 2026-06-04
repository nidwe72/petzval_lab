import 'dart:typed_data';

import 'package:flutter/material.dart';

import '../pipeline/renderer.dart';
import '../pipeline/types.dart';
import '../workspace/recipe.dart';

/// Full-resolution viewer with pinch/double-tap zoom and pan.
///
/// Triggered by double-tapping the editor preview. Renders the pipeline
/// against the full-resolution source (rather than the downsampled preview
/// source the editor uses for interactive feedback). Sharpening is still
/// bounded by SharpenModule's input cap (~4K-pixel output longest edge).
class FullResViewer extends StatefulWidget {
  final PipelineState state;

  const FullResViewer({super.key, required this.state});

  @override
  State<FullResViewer> createState() => _FullResViewerState();
}

class _FullResViewerState extends State<FullResViewer> {
  final Renderer _renderer = Renderer.create();
  final TransformationController _transform = TransformationController();

  Uint8List? _bytes;
  String? _error;
  double? _progress;

  @override
  void initState() {
    super.initState();
    _renderFull();
  }

  @override
  void dispose() {
    _renderer.dispose();
    _transform.dispose();
    super.dispose();
  }

  Future<void> _renderFull() async {
    try {
      final result = await _renderer.render(
        {
          'targetLongEdge': 0, // ignored when fullRes is true
          'fullRes': true,
          // Same expansion as the editor preview so the picked Sharpen algorithm
          // (USM/LapSRN/DeepInv/Upscayl) actually applies at full resolution.
          'modules': expandModulesForBackend(widget.state.modules),
        },
        onProgress: (f) {
          if (mounted) setState(() => _progress = f);
        },
      );
      if (!mounted) return;
      if (result.ok && result.bytes != null) {
        setState(() => _bytes = result.bytes);
      } else {
        setState(() => _error = '${result.status}'
            '${result.error != null ? " — ${result.error}" : ""}');
      }
    } catch (e) {
      if (!mounted) return;
      setState(() => _error = '$e');
    }
  }

  void _resetZoom() {
    _transform.value = Matrix4.identity();
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: Colors.black,
      appBar: AppBar(
        backgroundColor: Colors.black54,
        foregroundColor: Colors.white,
        elevation: 0,
        title: const Text('Full resolution'),
        actions: [
          IconButton(
            tooltip: 'Reset zoom',
            icon: const Icon(Icons.zoom_out_map),
            onPressed: _bytes == null ? null : _resetZoom,
          ),
        ],
      ),
      body: _build(),
    );
  }

  Widget _build() {
    if (_error != null) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(
            'render failed: $_error',
            style: const TextStyle(color: Colors.white70),
            textAlign: TextAlign.center,
          ),
        ),
      );
    }
    if (_bytes == null) {
      return Center(
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            CircularProgressIndicator(value: _progress),
            const SizedBox(height: 16),
            Text(
              _progress == null
                  ? 'Rendering full resolution…'
                  : 'Rendering full resolution… ${(_progress! * 100).round()}%',
              style: const TextStyle(color: Colors.white70),
            ),
          ],
        ),
      );
    }
    return InteractiveViewer(
      transformationController: _transform,
      minScale: 1.0,
      maxScale: 8.0,
      boundaryMargin: const EdgeInsets.all(double.infinity),
      child: Center(
        child: Image.memory(
          _bytes!,
          fit: BoxFit.contain,
          gaplessPlayback: true,
        ),
      ),
    );
  }
}
