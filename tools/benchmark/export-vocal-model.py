#!/usr/bin/env python3
"""Convert the official UMX vocals checkpoint to the app's ONNX model."""
import argparse
import hashlib
from pathlib import Path

import onnx
import torch
from openunmix import umx_spec


class DynamicVocals(torch.nn.Module):
    """Inference for the app's single-item batch with a variable frame count."""

    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, mixture):
        model = self.model
        mix = mixture.permute(3, 0, 1, 2)
        inputs = (mix[..., :model.nb_bins] + model.input_mean) * model.input_scale
        hidden = torch.tanh(model.bn1(model.fc1(inputs.reshape(-1, 2 * model.nb_bins)))).unsqueeze(1)
        recurrent, _ = model.lstm(hidden)
        features = torch.cat((hidden, recurrent), dim=-1).squeeze(1)
        features = torch.relu(model.bn2(model.fc2(features)))
        gains = model.bn3(model.fc3(features)).reshape(-1, 1, 2, 2049)
        vocals = torch.relu(gains * model.output_scale + model.output_mean) * mix
        return vocals.permute(1, 2, 3, 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("checkpoint", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    expected = "c8df74a528f7bd3be90e21e9ec734d43da3a8f9c58cbb95ac5c17b0ecb52b217"
    if hashlib.sha256(args.checkpoint.read_bytes()).hexdigest() != expected:
        parser.error("Expected the official UMX vocal checkpoint")
    torch.set_num_threads(2)
    model = umx_spec(targets=["vocals"], pretrained=False)["vocals"]
    model.load_state_dict(torch.load(args.checkpoint, map_location="cpu", weights_only=True), strict=False)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    model.eval()
    export = DynamicVocals(model).eval()
    with torch.inference_mode():
        torch.manual_seed(0)
        for frames in (19, 40, 87):
            example = torch.rand(1, 2, 2049, frames)
            torch.testing.assert_close(export(example), model(example))
    torch.onnx.export(export, (torch.zeros(1, 2, 2049, 40),), args.output,
                      input_names=["mixture"], output_names=["vocals"],
                      dynamic_axes={"mixture": {3: "frames"}, "vocals": {3: "frames"}},
                      opset_version=17)
    onnx.checker.check_model(str(args.output))


if __name__ == "__main__":
    main()
